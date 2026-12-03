package com.currencylens.currencylens;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/market")
public class HistoricalEventsController implements DisposableBean {
    private static final Duration FRESH_TTL = Duration.ofHours(4);
    private static final Duration RETRY_TTL = Duration.ofMinutes(2);
    private static final String COVERAGE = "已覆盖澳洲联储、美联储 FOMC、中国人民银行及国家外汇管理局公开公告；只表示公开记录，不代表全部国际新闻。";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NORMAL).build();
    /** 抓取全是网络等待，用虚拟线程代替公共 ForkJoinPool，不会占用 CPU 线程。 */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Object refreshLock = new Object();
    private volatile Events cache;
    private volatile Instant expires = Instant.EPOCH;
    private CompletableFuture<Events> inFlight;

    @Value("${currencylens.events.warmup:true}")
    private boolean warmup;

    public record Event(String date, String source, String title, String url, String category) {}
    public record Events(List<Event> events, List<String> errors, String coverage) {}
    private record FetchOutcome(List<Event> events, String error) {}

    /** 启动后在后台预抓一次，第一个打开页面的人不用等。 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        if (warmup) refreshAsync();
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }

    /**
     * 缓存新鲜时直接返回；过期但已有数据时先返回旧数据并在后台刷新；
     * 只有从未成功抓取过时才等待本次抓取。并发请求共享同一次抓取。
     */
    @GetMapping("/events")
    public Events events() {
        Events current = cache;
        if (current != null && Instant.now().isBefore(expires)) return current;
        CompletableFuture<Events> refresh = refreshAsync();
        if (current != null) return current;
        return refresh.join();
    }

    private CompletableFuture<Events> refreshAsync() {
        synchronized (refreshLock) {
            if (inFlight != null) return inFlight;
            CompletableFuture<Events> task = new CompletableFuture<>();
            inFlight = task;
            executor.execute(() -> {
                try {
                    task.complete(fetchAll());
                } catch (Throwable t) {
                    Events fallback = cache != null ? cache : new Events(List.of(), List.of("历史公告暂时不可用"), COVERAGE);
                    expires = Instant.now().plus(RETRY_TTL);
                    task.complete(fallback);
                } finally {
                    synchronized (refreshLock) {
                        if (inFlight == task) inFlight = null;
                    }
                }
            });
            return task;
        }
    }

    private Events fetchAll() {
        int currentYear = LocalDate.now(ZoneOffset.UTC).getYear();
        int minYear = currentYear - 2;
        List<CompletableFuture<FetchOutcome>> futures = new ArrayList<>();
        for (int year = minYear; year <= currentYear; year++) {
            final int targetYear = year;
            futures.add(CompletableFuture.supplyAsync(() -> loadRba(targetYear), executor));
            futures.add(CompletableFuture.supplyAsync(() -> loadFed(targetYear), executor));
        }
        futures.add(CompletableFuture.supplyAsync(() -> loadPbc(minYear), executor));
        futures.add(CompletableFuture.supplyAsync(() -> loadSafe(minYear), executor));

        var events = new ArrayList<Event>();
        var errors = new ArrayList<String>();
        for (CompletableFuture<FetchOutcome> future : futures) {
            FetchOutcome outcome = future.join();
            events.addAll(outcome.events());
            if (outcome.error() != null) errors.add(outcome.error());
        }
        Events previous = cache;
        if (events.isEmpty() && previous != null && !previous.events().isEmpty()) {
            // 本次全部失败时保留上一次的成功结果，稍后重试
            expires = Instant.now().plus(RETRY_TTL);
            return previous;
        }
        events.sort(Comparator.comparing(Event::date).reversed());
        Events result = new Events(List.copyOf(events), List.copyOf(errors), COVERAGE);
        cache = result;
        // 部分来源失败时 30 分钟后补抓，全部成功则缓存 4 小时
        Duration ttl = events.isEmpty() ? RETRY_TTL : errors.isEmpty() ? FRESH_TTL : Duration.ofMinutes(30);
        expires = Instant.now().plus(ttl);
        return result;
    }

    private String get(String url) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "CurrencyLens/1.0 (educational research)")
                .GET()
                .build();
        var res = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
        return res.body();
    }

    private FetchOutcome loadRba(int year) {
        String base = "https://www.rba.gov.au/media-releases/" + year + "/";
        try {
            List<Event> out = parseRba(get(base), base);
            if (out.isEmpty()) throw new IllegalStateException("no archive items");
            return new FetchOutcome(out, null);
        } catch (Exception e) {
            return new FetchOutcome(List.of(), "澳洲联储 " + year + " 年公告未能获取");
        }
    }

    static List<Event> parseRba(String html, String base) {
        var out = new ArrayList<Event>();
        for (Element item : Jsoup.parse(html, base).select("article.rss-mr-item")) {
            Element link = item.selectFirst("a[itemprop=url]"), time = item.selectFirst("time[datetime]");
            if (link == null || time == null || time.attr("datetime").length() < 10) continue;
            String title = link.text();
            String url = link.absUrl("href");
            if (!url.startsWith("https://www.rba.gov.au/")) continue;
            out.add(new Event(time.attr("datetime").substring(0, 10), "澳洲联储", title, url, "AUD"));
        }
        return out;
    }

    private FetchOutcome loadFed(int year) {
        String base = "https://www.federalreserve.gov/newsevents/pressreleases/" + year + "-press-fomc.htm";
        try {
            List<Event> out = parseFed(get(base), base);
            if (out.isEmpty()) throw new IllegalStateException("no archive items");
            return new FetchOutcome(out, null);
        } catch (Exception e) {
            return new FetchOutcome(List.of(), "美联储 " + year + " 年公告未能获取");
        }
    }

    static List<Event> parseFed(String html, String base) {
        var out = new ArrayList<Event>();
        for (Element row : Jsoup.parse(html, base).select("div.row.eventlist div.row")) {
            Element link = row.selectFirst("a[href*=monetary]"), time = row.selectFirst("time");
            if (link == null || time == null) continue;
            LocalDate date;
            try {
                date = LocalDate.parse(time.text(), java.time.format.DateTimeFormatter.ofPattern("M/d/uuuu"));
            } catch (Exception e) {
                continue;
            }
            String url = link.absUrl("href");
            if (!url.startsWith("https://www.federalreserve.gov/")) continue;
            out.add(new Event(date.toString(), "美联储", link.text(), url, "USD"));
        }
        return out;
    }

    private FetchOutcome loadPbc(int minYear) {
        List<String> urls = List.of(
                "https://www.pbc.gov.cn/goutongjiaoliu/113456/113469/index.html",
                "https://www.pbc.gov.cn/zhengcehuobisi/125207/125227/index.html"
        );
        String cutoff = minYear + "-01-01";
        Map<String, Event> deduped = new LinkedHashMap<>();
        int succeeded = 0;
        for (String base : urls) {
            try {
                for (Event ev : parsePbc(get(base), base, cutoff)) {
                    deduped.putIfAbsent(ev.url(), ev);
                }
                succeeded++;
            } catch (Exception ignored) {
            }
        }
        if (succeeded == 0 || deduped.isEmpty()) {
            return new FetchOutcome(List.of(), "中国人民银行近期公告未能获取");
        }
        return new FetchOutcome(List.copyOf(deduped.values()), null);
    }

    static List<Event> parsePbc(String html, String base, String cutoff) {
        var out = new ArrayList<Event>();
        for (Element row : Jsoup.parse(html, base).select("tr")) {
            Element link = row.selectFirst("a[href]"), time = row.selectFirst("span.hui12");
            if (link == null || time == null) continue;
            String date = time.text().trim();
            if (!date.matches("\\d{4}-\\d{2}-\\d{2}") || date.compareTo(cutoff) < 0) continue;
            String url = link.absUrl("href");
            if (!url.startsWith("https://www.pbc.gov.cn/") || url.contains("#")) continue;
            String text = link.text().trim();
            String attrTitle = link.attr("title").trim();
            String title = (!attrTitle.isEmpty() && !"true".equalsIgnoreCase(attrTitle) && text.endsWith("..."))
                    ? attrTitle
                    : text;
            if (title.isEmpty()) continue;
            out.add(new Event(date, "中国人民银行", title, url, "CNY"));
        }
        return out;
    }

    private FetchOutcome loadSafe(int minYear) {
        String cutoff = minYear + "-01-01";
        List<Event> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int maxPages = 25;
        int batchSize = 5;
        boolean reachedCutoff = false;
        int succeededPages = 0;

        for (int start = 1; start <= maxPages && !reachedCutoff; start += batchSize) {
            List<CompletableFuture<List<Event>>> batch = new ArrayList<>();
            for (int page = start; page < start + batchSize && page <= maxPages; page++) {
                final int pageNum = page;
                batch.add(CompletableFuture.supplyAsync(() -> fetchSafePage(pageNum), executor));
            }
            for (CompletableFuture<List<Event>> future : batch) {
                List<Event> pageItems = future.join();
                if (pageItems == null) continue;
                succeededPages++;
                for (Event ev : pageItems) {
                    if (ev.date().compareTo(cutoff) < 0) {
                        reachedCutoff = true;
                        continue;
                    }
                    if (seen.add(ev.url())) {
                        out.add(ev);
                    }
                }
            }
        }
        if (succeededPages == 0 || out.isEmpty()) {
            return new FetchOutcome(List.of(), "国家外汇管理局公告未能获取");
        }
        return new FetchOutcome(out, null);
    }

    private List<Event> fetchSafePage(int pageNum) {
        String base = pageNum == 1
                ? "https://www.safe.gov.cn/safe/whxw/index.html"
                : "https://www.safe.gov.cn/safe/whxw/index_" + pageNum + ".html";
        try {
            return parseSafe(get(base), base);
        } catch (Exception e) {
            return null;
        }
    }

    static List<Event> parseSafe(String html, String base) {
        List<Event> pageOut = new ArrayList<>();
        for (Element li : Jsoup.parse(html, base).select("li")) {
            Element link = li.selectFirst("dt a[href]"), time = li.selectFirst("dd");
            if (link == null || time == null) continue;
            String date = time.text().trim();
            if (!date.matches("\\d{4}-\\d{2}-\\d{2}")) continue;
            String url = link.absUrl("href");
            if (!url.startsWith("https://www.safe.gov.cn/")) continue;
            String title = link.attr("title").trim();
            if (title.isEmpty()) title = link.text().trim();
            if (title.isEmpty()) continue;
            pageOut.add(new Event(date, "国家外汇管理局", title, url, "CNY"));
        }
        return pageOut;
    }
}
