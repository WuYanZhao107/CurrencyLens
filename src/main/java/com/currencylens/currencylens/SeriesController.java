package com.currencylens.currencylens;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.*;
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
public class SeriesController {
    private static final int CACHE_LIMIT = 24;
    private static final Duration CACHE_TTL = Duration.ofMinutes(15);

    private final RestClient client;
    private final Supplier<String> keySupplier;
    private final Map<String, CachedSeries> cache =
            Collections.synchronizedMap(new LinkedHashMap<String, CachedSeries>(CACHE_LIMIT, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSeries> eldest) {
                    return size() > CACHE_LIMIT;
                }
            });
    /** 只有同一个请求键会互相等待；不同货币对或区间可以并行请求。 */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    record SeriesPoint(String date, BigDecimal rate) {}
    record Series(String pair, String source, List<SeriesPoint> points) {}
    record CachedSeries(Series data, Instant expires) {}

    private static RestClient defaultRestClient() {
        var httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        var factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(12));
        return RestClient.builder().requestFactory(factory).build();
    }

    @Autowired
    public SeriesController(@Value("${currencylens.twelve-data-api-key:}") String configuredKey) {
        this(defaultRestClient(), () -> (configuredKey != null && !configuredKey.isBlank()) ? configuredKey.trim() : System.getenv("TWELVE_DATA_API_KEY"));
    }

    SeriesController(RestClient client, Supplier<String> keySupplier) {
        this.client = client;
        this.keySupplier = keySupplier;
    }

    @GetMapping("/series")
    public Series series(@RequestParam String pair, @RequestParam String from, @RequestParam String to) {
        if (!MarketController.PAIRS.contains(pair))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持的货币对");
        LocalDate first, last;
        try {
            first = LocalDate.parse(from);
            last = LocalDate.parse(to);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "日期格式无效");
        }
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (first.isAfter(last) || last.isAfter(today) || first.isBefore(today.minusYears(20).minusMonths(1)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "日期范围无效");
        String key = keySupplier.get();
        if (key == null || key.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "未配置报价数据源");

        String cacheKey = pair + ":" + first + ":" + last;
        CachedSeries stored = cache.get(cacheKey);
        if (stored != null && Instant.now().isBefore(stored.expires())) return stored.data();

        synchronized (locks.computeIfAbsent(cacheKey, k -> new Object())) {
            stored = cache.get(cacheKey);
            if (stored != null && Instant.now().isBefore(stored.expires())) return stored.data();
            try {
                Series result = fetch(pair, first, last, key);
                cache.put(cacheKey, new CachedSeries(result, Instant.now().plus(CACHE_TTL)));
                return result;
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Twelve Data 历史数据暂时不可用");
            } finally {
                locks.remove(cacheKey);
            }
        }
    }

    private Series fetch(String pair, LocalDate first, LocalDate last, String key) {
        Map<LocalDate, BigDecimal> rates = new TreeMap<>();
        LocalDate start = first;
        while (!start.isAfter(last)) {
            LocalDate end = start.plusYears(8).minusDays(1);
            if (end.isAfter(last)) end = last;
            // end_date is exclusive; include the final requested day.
            @SuppressWarnings("unchecked") Map<String, Object> body = client.get()
                    .uri("https://api.twelvedata.com/time_series?symbol={pair}&interval=1day&start_date={start}&end_date={end}&apikey={key}", pair, start, end.plusDays(1), key)
                    .retrieve().body(Map.class);
            if (body == null || !(body.get("values") instanceof List<?> values)) throw new IllegalStateException("provider response unavailable");
            for (Object item : values) {
                if (!(item instanceof Map<?, ?> row) || row.get("datetime") == null || row.get("close") == null) continue;
                LocalDate date = LocalDate.parse(row.get("datetime").toString().substring(0, 10));
                if (!date.isBefore(first) && !date.isAfter(last)) rates.put(date, new BigDecimal(row.get("close").toString()));
            }
            start = end.plusDays(1);
        }
        if (rates.isEmpty()) throw new IllegalStateException("no data");
        return new Series(pair, "Twelve Data · 日线收盘价",
                rates.entrySet().stream().map(e -> new SeriesPoint(e.getKey().toString(), e.getValue())).toList());
    }
}
