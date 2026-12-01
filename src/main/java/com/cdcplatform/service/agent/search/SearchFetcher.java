package com.cdcplatform.service.agent.search;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * 唯一的 HTTP 出口：搜索源和正文抓取都走这里。
 *
 * <p>两个坑：① 不伪装浏览器 UA 会被搜索引擎判定为爬虫直接返回空页；
 * ② JDK 的 HttpClient 不会自动解压 gzip，声明了 Accept-Encoding 就必须自己 gunzip，
 * 否则拿到的是乱码二进制。
 */
public final class SearchFetcher {

    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36";
    /** 搜狗结果页约 1.1MB，留 3MB 上限防止异常页面把内存打满。 */
    private static final int MAX_BODY_BYTES = 3 * 1024 * 1024;
    private static final Pattern CHARSET = Pattern.compile("charset=([\\w-]+)", Pattern.CASE_INSENSITIVE);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private SearchFetcher() { }

    public static String get(String url, Duration timeout, String referer) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .header("Accept-Encoding", "gzip")
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .header("Upgrade-Insecure-Requests", "1")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .header("Sec-Fetch-User", "?1")
                .GET();
        if (referer != null && !referer.isBlank()) builder.header("Referer", referer);

        HttpResponse<InputStream> response = CLIENT.send(builder.build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream raw = response.body()) {
            if (response.statusCode() != 200) throw new IllegalStateException("HTTP " + response.statusCode());
            String encoding = response.headers().firstValue("Content-Encoding").orElse("");
            InputStream stream = encoding.toLowerCase(Locale.ROOT).contains("gzip") ? new GZIPInputStream(raw) : raw;
            byte[] bytes = stream.readNBytes(MAX_BODY_BYTES);
            return new String(bytes, charset(response.headers().firstValue("Content-Type").orElse("")));
        }
    }

    /** 国内站点仍常见 gb2312，按 GB18030 解才不会乱码。 */
    private static Charset charset(String contentType) {
        Matcher matcher = CHARSET.matcher(contentType == null ? "" : contentType);
        if (!matcher.find()) return StandardCharsets.UTF_8;
        try {
            Charset found = Charset.forName(matcher.group(1));
            return "gb2312".equalsIgnoreCase(found.name()) ? Charset.forName("GB18030") : found;
        } catch (Exception e) {
            return StandardCharsets.UTF_8;
        }
    }
}
