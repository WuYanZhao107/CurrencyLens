package com.currencylens.currencylens;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/market")
public class MarketController {
    static final List<String> PAIRS = List.of("USD/CNY", "AUD/CNY", "AUD/USD");
    private static final Duration HISTORY_TTL = Duration.ofMinutes(15);
    private static final Duration LIVE_QUOTE_TTL = Duration.ofSeconds(30);
    /** 外部报价失败或未配置 Key 时，参考汇率缓存更久，避免额度耗尽后反复请求数据商。 */
    private static final Duration REFERENCE_QUOTE_TTL = Duration.ofSeconds(60);
    private static final int RANGE_CACHE_LIMIT = 16;

    private final RestClient client;
    private final Supplier<String> twelveKeySupplier;
    private final Supplier<String> finnhubKeySupplier;

    private final Object historyLock = new Object();
    private volatile History cachedHistory;
    private volatile Instant historyExpires = Instant.EPOCH;

    /** 每个货币对一把锁：一个货币对的慢请求不会挡住其他货币对。 */
    private final Map<String, Object> quoteLocks = new ConcurrentHashMap<>();
    private final Map<String, CachedQuote> quoteCache = new ConcurrentHashMap<>();

    private final Map<String, Object> rangeLocks = new ConcurrentHashMap<>();
    private final Map<String, CachedHistory> rangeHistoryCache =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedHistory>(RANGE_CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedHistory> eldest) {
                    return size() > RANGE_CACHE_LIMIT;
                }
            });

    private static RestClient defaultRestClient() {
        var httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        var factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(12));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Autowired
    public MarketController(
            @Value("${currencylens.twelve-data-api-key:}") String twelveKey,
            @Value("${currencylens.finnhub-api-key:}") String finnhubKey) {
        this(
                defaultRestClient(),
                () -> firstNonBlank(twelveKey, System.getenv("TWELVE_DATA_API_KEY")),
                () -> firstNonBlank(finnhubKey, System.getenv("FINNHUB_API_KEY"))
        );
    }

    MarketController() {
        this(
                defaultRestClient(),
                () -> System.getenv("TWELVE_DATA_API_KEY"),
                () -> System.getenv("FINNHUB_API_KEY")
        );
    }

    MarketController(RestClient client, Supplier<String> twelveKeySupplier, Supplier<String> finnhubKeySupplier) {
        this.client = client;
        this.twelveKeySupplier = twelveKeySupplier;
        this.finnhubKeySupplier = finnhubKeySupplier;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    record Frankfurter(Map<String, Map<String, BigDecimal>> rates) {}
    record Point(String date, BigDecimal usdCny, BigDecimal audCny, BigDecimal audUsd) {}
    record History(List<Point> points, String source) {}
    record CachedHistory(History history, Instant expires) {}
    record Quote(String pair, BigDecimal rate, String time) {}
    record Quotes(String mode, String source, List<Quote> quotes, String message) {}
    record CachedQuote(Quotes quotes, Instant expires) {}

    @GetMapping("/history/range")
    public History historyRange(@RequestParam String from, @RequestParam String to) {
        YearMonth first, last;
        try {
            first = YearMonth.parse(from);
            last = YearMonth.parse(to);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "月份格式应为 YYYY-MM");
        }
        var current = YearMonth.now(ZoneOffset.UTC);
        if (first.isAfter(last) || last.isAfter(current) || first.isBefore(current.minusMonths(239))
                || ChronoUnit.MONTHS.between(first, last) >= 240)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择过去 20 年内的月份，且开始月份不晚于结束月份");

        String cacheKey = first + ":" + last;
        CachedHistory cached = rangeHistoryCache.get(cacheKey);
        if (cached != null && Instant.now().isBefore(cached.expires())) return cached.history();

        // 同一区间的并发请求只向数据源发一次
        synchronized (rangeLocks.computeIfAbsent(cacheKey, k -> new Object())) {
            cached = rangeHistoryCache.get(cacheKey);
            if (cached != null && Instant.now().isBefore(cached.expires())) return cached.history();
            LocalDate end = last.atEndOfMonth();
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            if (end.isAfter(today)) end = today;
            try {
                List<Point> points = fetchFrankfurter(first.atDay(1), end);
                History history = new History(points, "Frankfurter v1 / ECB reference rates");
                rangeHistoryCache.put(cacheKey, new CachedHistory(history, Instant.now().plus(HISTORY_TTL)));
                return history;
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "历史汇率暂时不可用，请稍后重试");
            } finally {
                rangeLocks.remove(cacheKey);
            }
        }
    }

    @GetMapping("/history")
    public History history() {
        History current = cachedHistory;
        if (current != null && Instant.now().isBefore(historyExpires)) return current;
        synchronized (historyLock) {
            if (cachedHistory != null && Instant.now().isBefore(historyExpires)) return cachedHistory;
            try {
                LocalDate end = LocalDate.now(ZoneOffset.UTC);
                List<Point> points = fetchFrankfurter(end.minusDays(400), end);
                if (points.size() < 2) throw new IllegalStateException("insufficient data");
                cachedHistory = new History(points, "Frankfurter v1 / ECB reference rates");
                historyExpires = Instant.now().plus(HISTORY_TTL);
                return cachedHistory;
            } catch (Exception e) {
                if (cachedHistory != null) {
                    // 数据源暂时不可用时继续提供旧数据，2 分钟后再重试
                    historyExpires = Instant.now().plus(Duration.ofMinutes(2));
                    return cachedHistory;
                }
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "历史汇率暂时不可用，请稍后重试");
            }
        }
    }

    private List<Point> fetchFrankfurter(LocalDate from, LocalDate to) {
        String url = "https://api.frankfurter.dev/v1/" + from + ".." + to + "?base=EUR&symbols=USD,AUD,CNY";
        Frankfurter response = client.get().uri(url).retrieve().body(Frankfurter.class);
        if (response == null || response.rates() == null) throw new IllegalStateException("empty data");
        String firstDate = from.toString(), lastDate = to.toString();
        return response.rates().entrySet().stream()
                .filter(e -> e.getKey().compareTo(firstDate) >= 0 && e.getKey().compareTo(lastDate) <= 0)
                .filter(e -> hasAll(e.getValue()))
                .sorted(Map.Entry.comparingByKey())
                .map(e -> {
                    var r = e.getValue();
                    return new Point(e.getKey(), cross(r.get("CNY"), r.get("USD")), cross(r.get("CNY"), r.get("AUD")), cross(r.get("USD"), r.get("AUD")));
                })
                .toList();
    }

    /** 某天缺少任一币种或出现 0 时跳过该天，避免整段历史因一条坏数据失败。 */
    private static boolean hasAll(Map<String, BigDecimal> r) {
        if (r == null) return false;
        for (String code : List.of("USD", "AUD", "CNY")) {
            BigDecimal v = r.get(code);
            if (v == null || v.signum() <= 0) return false;
        }
        return true;
    }

    private static BigDecimal cross(BigDecimal a, BigDecimal b) {
        return a.divide(b, 6, RoundingMode.HALF_UP);
    }

    @GetMapping("/quote")
    public Quotes quote(@RequestParam String pair) {
        if (!PAIRS.contains(pair))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的货币对");
        CachedQuote entry = quoteCache.get(pair);
        if (entry != null && Instant.now().isBefore(entry.expires())) return entry.quotes();

        synchronized (quoteLocks.computeIfAbsent(pair, k -> new Object())) {
            entry = quoteCache.get(pair);
            if (entry != null && Instant.now().isBefore(entry.expires())) return entry.quotes();

            String twelveKey = twelveKeySupplier.get();
            String finnhubKey = finnhubKeySupplier.get();
            boolean hasTwelve = present(twelveKey);
            boolean hasFinnhub = present(finnhubKey);
            boolean twelveFailed = false;
            Quotes result = null;

            if (hasTwelve) {
                try {
                    result = fetchTwelveQuote(pair, twelveKey);
                } catch (Exception e) {
                    twelveFailed = true;
                }
            }
            if (result == null && hasFinnhub) {
                try {
                    String msg = twelveFailed
                            ? "Twelve Data 暂不可用，已切换为 Finnhub 备选实时报价。"
                            : "Finnhub 实时报价；历史日线由 Frankfurter / ECB 提供。";
                    result = fetchFinnhubQuote(pair, finnhubKey, msg);
                } catch (Exception ignored) {
                }
            }
            if (result == null) {
                String msg = (hasTwelve || hasFinnhub)
                        ? "外部报价获取失败或额度不足，已切换为每日参考汇率。"
                        : "未配置 Twelve Data / Finnhub Key，当前为每日参考汇率。";
                result = referenceQuote(pair, msg);
            }

            Duration ttl = "live".equals(result.mode()) ? LIVE_QUOTE_TTL : REFERENCE_QUOTE_TTL;
            quoteCache.put(pair, new CachedQuote(result, Instant.now().plus(ttl)));
            return result;
        }
    }

    private Quotes fetchTwelveQuote(String pair, String key) {
        @SuppressWarnings("unchecked") Map<String, Object> data = client.get()
                .uri("https://api.twelvedata.com/exchange_rate?symbol={pair}&apikey={key}", pair, key)
                .retrieve().body(Map.class);
        if (data == null || data.get("rate") == null || data.get("timestamp") == null)
            throw new IllegalStateException("provider response unavailable");
        String time = Instant.ofEpochSecond(Long.parseLong(data.get("timestamp").toString())).toString();
        Quote quote = new Quote(pair, new BigDecimal(data.get("rate").toString()), time);
        return new Quotes("live", "Twelve Data", List.of(quote), "报价时间由数据源提供，时效取决于账户与市场。");
    }

    private Quotes fetchFinnhubQuote(String pair, String key, String message) {
        @SuppressWarnings("unchecked") Map<String, Object> data = client.get()
                .uri("https://finnhub.io/api/v1/forex/rates?base=USD&token={key}", key)
                .retrieve().body(Map.class);
        if (data == null || !(data.get("quote") instanceof Map<?, ?> quotesMap))
            throw new IllegalStateException("finnhub response unavailable");
        Object cnyObj = quotesMap.get("CNY");
        Object audObj = quotesMap.get("AUD");
        if (cnyObj == null || audObj == null)
            throw new IllegalStateException("finnhub missing currencies");
        BigDecimal cny = new BigDecimal(cnyObj.toString());
        BigDecimal aud = new BigDecimal(audObj.toString());
        if (aud.signum() <= 0 || cny.signum() <= 0)
            throw new IllegalStateException("invalid finnhub rate");
        BigDecimal rate = switch (pair) {
            case "USD/CNY" -> cny.setScale(6, RoundingMode.HALF_UP);
            case "AUD/USD" -> BigDecimal.ONE.divide(aud, 6, RoundingMode.HALF_UP);
            case "AUD/CNY" -> cny.divide(aud, 6, RoundingMode.HALF_UP);
            default -> throw new IllegalArgumentException("unsupported pair");
        };
        return new Quotes("live", "Finnhub", List.of(new Quote(pair, rate, Instant.now().toString())), message);
    }

    private Quotes referenceQuote(String pair, String message) {
        Point p = history().points().getLast();
        BigDecimal rate = switch (pair) {
            case "USD/CNY" -> p.usdCny();
            case "AUD/CNY" -> p.audCny();
            case "AUD/USD" -> p.audUsd();
            default -> throw new IllegalArgumentException("unsupported pair");
        };
        return new Quotes("daily", "Frankfurter / ECB", List.of(new Quote(pair, rate, p.date())), message);
    }
}
