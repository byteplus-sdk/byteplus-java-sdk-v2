package com.byteplus.llmshield;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.CloseableHttpResponse;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.net.URIBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

// 客户端类
public class ApiClient {
    public static final String OPTION_PROXY_ADDR = "ProxyAddr";
    public static final String OPTION_CONN_MAX = "ConnMax";
    public static final String OPTION_TIMEOUT = "Timeout";
    public static final String OPTION_REWRITE_URL = "RewriteUrl";

    private static final String CONTENT_TYPE_HEADER = "application/json";
    private static final long FIVE_MINUTES_MS = 5 * 60 * 1000;

    // ObjectMapper 是线程安全的，作为静态单例复用
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private final String url;
    private final String ak;
    private final String sk;
    private final String region;
    private final String rewriteHost;
    private final CloseableHttpClient httpClient;

    private ApiClient(String url, String ak, String sk, String region, long timeout) {
        this.url = url;
        this.ak = ak;
        this.sk = sk;
        this.region = region;
        this.rewriteHost = null;

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(timeout))
                .setResponseTimeout(Timeout.ofMilliseconds(timeout))
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(timeout))
                .build();

        long connTtl = Math.min(timeout * 50, FIVE_MINUTES_MS);
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setTimeToLive(TimeValue.ofMilliseconds(connTtl))
                .build();
        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(connectionConfig)
                .setValidateAfterInactivity(TimeValue.ofSeconds(30))
                .build();
        this.httpClient = HttpClientBuilder.create()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .evictIdleConnections(TimeValue.ofMinutes(1))
                .evictExpiredConnections()
                .build();
    }

    private ApiClient(String url, String ak, String sk, String region, long timeout, String proxy, int connMax) throws MalformedURLException {
        this(url, ak, sk, region, timeout, proxy, connMax, null);
    }

    private ApiClient(String url, String ak, String sk, String region, long timeout, String proxy, int connMax,
                      String rewriteHost) throws MalformedURLException {
        this.url = url;
        this.ak = ak;
        this.sk = sk;
        this.region = region;
        this.rewriteHost = rewriteHost;

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(timeout))
                .setResponseTimeout(Timeout.ofMilliseconds(timeout))
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(timeout))
                .build();

        long connTtl = Math.min(timeout * 50, FIVE_MINUTES_MS);
        ConnectionConfig connectionConfig = ConnectionConfig.custom()
                .setTimeToLive(TimeValue.ofMilliseconds(connTtl))
                .build();
        PoolingHttpClientConnectionManagerBuilder cmBuilder = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(connectionConfig)
                .setValidateAfterInactivity(TimeValue.ofSeconds(30));
        if (connMax > 0) {
            cmBuilder.setMaxConnTotal(connMax).setMaxConnPerRoute(connMax);
        }
        PoolingHttpClientConnectionManager connectionManager = cmBuilder.build();

        HttpClientBuilder builder = HttpClientBuilder.create()
                .setConnectionManager(connectionManager)
                .setDefaultRequestConfig(requestConfig)
                .evictIdleConnections(TimeValue.ofMinutes(1))
                .evictExpiredConnections();
        if (proxy != null && !proxy.isEmpty()) {
            try {
                URL purl = new URL(proxy);
                String p_protocol = purl.getProtocol();
                String p_host = purl.getHost();
                int p_port = purl.getPort();
                if (p_port < 0) {
                    p_port = purl.getDefaultPort();
                }
                HttpHost httpsProxy = new HttpHost(p_protocol, p_host, p_port);
                builder.setProxy(httpsProxy);
            } catch (MalformedURLException e) {
                throw new IllegalArgumentException("Invalid Proxy Info：" + proxy, e);
            }
        }

        this.httpClient = builder.build();
    }

    /**
     * 创建新的客户端实例
     *
     * @param url     API 请求的基础 URL
     * @param ak      访问密钥
     * @param sk      密钥
     * @param region  区域
     * @param timeout 连接超时时间（毫秒）
     * @return 客户端实例
     */
    public static ApiClient New(String url, String ak, String sk, String region, long timeout) {
        return new ApiClient(url, ak, sk, region, timeout);
    }

    /**
     * 创建新的客户端实例
     *
     * @param url     API 请求的基础 URL
     * @param ak      访问密钥
     * @param sk      密钥
     * @param region  区域
     * @param proxy   代理地址（如 http://127.0.0.1:8080，无代理则传 null）
     * @param connMax 最大连接数
     * @param timeout 连接超时时间（毫秒）
     * @return 客户端实例
     * @throws MalformedURLException 如果 URL 格式不正确
     */
    public static ApiClient New(String url, String ak, String sk, String region, long timeout, String proxy, int connMax) throws MalformedURLException {
        return new ApiClient(url, ak, sk, region, timeout, proxy, connMax);
    }

    /**
     * 创建新的客户端实例。RewriteUrl 仅用于签名 Host，不覆盖实际请求 Host。
     */
    @SuppressWarnings("unchecked")
    public static ApiClient NewWithOptions(String url, String ak, String sk, String region, String jsonConfig)
            throws Exception {
        Map<String, Object> config = jsonConfig == null || jsonConfig.isEmpty()
                ? null
                : OBJECT_MAPPER.readValue(jsonConfig, Map.class);

        String proxy = null;
        int connMax = 0;
        long timeout = 0;
        String rewriteHost = null;
        if (config != null) {
            Object proxyValue = config.get(OPTION_PROXY_ADDR);
            if (proxyValue instanceof String) {
                proxy = (String) proxyValue;
            }
            Object connMaxValue = config.get(OPTION_CONN_MAX);
            if (connMaxValue instanceof Number) {
                connMax = ((Number) connMaxValue).intValue();
            }
            Object timeoutValue = config.get(OPTION_TIMEOUT);
            if (timeoutValue instanceof Number) {
                timeout = ((Number) timeoutValue).longValue();
            }
            Object rewriteUrlValue = config.get(OPTION_REWRITE_URL);
            if (rewriteUrlValue instanceof String && !((String) rewriteUrlValue).isEmpty()) {
                URI rewriteUri = URI.create((String) rewriteUrlValue);
                rewriteHost = rewriteUri.getHost();
                if (rewriteHost == null || rewriteHost.isEmpty()) {
                    throw new IllegalArgumentException("RewriteUrl must include a valid host");
                }
                if (rewriteUri.getPort() >= 0) {
                    rewriteHost = rewriteHost + ":" + rewriteUri.getPort();
                }
            }
        }
        return new ApiClient(url, ak, sk, region, timeout, proxy, connMax, rewriteHost);
    }

    private void signRequest(HttpPost request, URI uri, String action) throws Exception {
        Sign sign = new Sign();
        sign.DoSignRequest(request, uri, action, ak, sk, region, rewriteHost);
    }

    /**
     * 关闭客户端，释放连接池资源
     *
     * @throws IOException 如果关闭时发生 IO 异常
     */
    public void Close() throws IOException {
        if (this.httpClient != null) {
            this.httpClient.close();
        }
    }

    /**
     * 设置环境
     *
     * @param IsDev 是否为 dev 环境
     */
    public void SetServiceDev(boolean IsDev) {
        Sign.setServiceDev(IsDev);
    }

    /**
     * 获取服务代码
     *
     * @return 返回运行环境信息
     */
    public String GetServiceCode() {
        return Sign.getServiceCode();
    }

    /**
     * 多模态、多轮对话审核
     *
     * @param request 审核请求对象
     * @return 审核响应对象
     * @throws Exception 网络请求或解析响应时发生错误
     */
    public ModerateV2Response Moderate(ModerateV2Request request) throws Exception {
        if (request == null) {
            request = new ModerateV2Request();
        }

        String requestBody = OBJECT_MAPPER.writeValueAsString(request);

        URIBuilder uriBuilder = new URIBuilder(url + "/v2/moderate");
        uriBuilder.addParameter("Action", "Moderate");
        uriBuilder.addParameter("Version", "2025-08-31");
        URI uri = uriBuilder.build();
        HttpPost httpPost = new HttpPost(uri);
        httpPost.setHeader("Content-Type", CONTENT_TYPE_HEADER);
        httpPost.setEntity(new StringEntity(requestBody, StandardCharsets.UTF_8));

        signRequest(httpPost, uri, "Moderate");

        try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
            int statusCode = response.getCode();
            String responseBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            if (statusCode != 200) {
                throw new IOException("HTTP request failed with status code: " + statusCode + ", response: " + responseBody);
            }
            return OBJECT_MAPPER.readValue(responseBody, ModerateV2Response.class);
        }
    }

    /**
     * 流式审核
     *
     * @param request 审核请求对象
     * @param session 流式会话对象
     * @return 审核响应对象
     * @throws Exception 网络请求或解析响应时发生错误
     */
    public ModerateV2Response ModerateStream(ModerateV2Request request, ModerateV2StreamSession session) throws Exception {
        if (request == null) {
            request = new ModerateV2Request();
        }
        // 本接口不支持非流式调用
        if (request.getUseStream() == 0 || session == null) {
            throw new IllegalArgumentException("useStream cannot be 0, session cannot be null");
        }

        debugLogModerateStreamMessage(session.isDebug(), "current_increment", request.getMessage());

        if (session.getRequest() == null) {
            session.setRequest(new ModerateV2Request(request));
        } else {
            session.appendRequestContent(request);
        }
        if (session.useFixedSendWindow() && session.getSendWindowBytes() <= 0) {
            session.setSendWindowBytes(10);
        }
        if (!session.isNeedSend()) {
            debugLogModerateStreamResult(session.isDebug(), "returned_incremental", null);
            if (session.useNilOnNotSend()) {
                return null;
            }
            if (session.useIncrementalReturn()) {
                return emptyIncrementalModerateStreamResponse(session.getDefaultOut());
            }
            return session.getDefaultOut();
        }
        session.setStreamSendLen(0);
        if (!session.useFixedSendWindow() && session.getCurrentSendWindow() > 0) {
            session.growSendWindow();
        }

        debugLogModerateStreamMessage(session.isDebug(), "actual_submit", session.getRequest().getMessage());

        String requestBody = OBJECT_MAPPER.writeValueAsString(session.getRequest());

        URIBuilder uriBuilder = new URIBuilder(url + "/v2/moderate");
        uriBuilder.addParameter("Action", "Moderate");
        uriBuilder.addParameter("Version", "2025-08-31");
        URI uri = uriBuilder.build();
        HttpPost httpPost = new HttpPost(uri);
        httpPost.setHeader("Content-Type", CONTENT_TYPE_HEADER);
        httpPost.setEntity(new StringEntity(requestBody, StandardCharsets.UTF_8));

        signRequest(httpPost, uri, "Moderate");

        try (CloseableHttpResponse response = httpClient.execute(httpPost)) {
            int statusCode = response.getCode();
            if (response.getEntity() == null) {
                throw new IOException("HTTP response entity is null, status code: " + statusCode);
            }
            String responseBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
            ModerateV2Response moderateResponse = OBJECT_MAPPER.readValue(responseBody, ModerateV2Response.class);
            debugLogModerateStreamResult(session.isDebug(), "current_response", moderateResponse);
            if (session.useIncrementalReturn()) {
                int cacheWindowBytes = session.useResponseCache() ? session.getCacheWindowBytes() : 0;
                moderateResponse = trimModerateStreamResponseIncrement(
                        moderateResponse,
                        session,
                        cacheWindowBytes,
                        request.getUseStream() == 2
                );
            }
            debugLogModerateStreamResult(session.isDebug(), "returned_incremental", moderateResponse);
            session.setDefaultOut(moderateResponse);
            session.setStreamSendLen(0);
            return moderateResponse;
        }
    }

    private static ModerateV2Response trimModerateStreamResponseIncrement(
            ModerateV2Response response,
            ModerateV2StreamSession session,
            int cacheWindowBytes,
            boolean flushTail
    ) throws IOException {
        if (response == null) {
            return null;
        }

        ModerateV2Response trimmed = cloneModerateV2Response(response);
        if (trimmed == null) {
            return response;
        }

        String[] contentParts = applyModerateStreamCacheWindow(
                session.getPendingContentTail(),
                incrementalStreamString(session.getLastContentInfo(), safeContentInfo(response)),
                cacheWindowBytes,
                flushTail
        );
        trimmed.getResult().setContentInfo(contentParts[0]);
        session.setPendingContentTail(contentParts[1]);
        session.setLastContentInfo(safeContentInfo(response));

        MessageV2 replacement = getModerateReplacementMessage(trimmed);
        MessageV2 fullReplacement = getModerateReplacementMessage(response);
        if (replacement != null && fullReplacement != null) {
            String[] replacementParts = applyModerateStreamCacheWindow(
                    session.getPendingReplacementTail(),
                    incrementalStreamString(session.getLastReplacementContent(), nullToEmpty(fullReplacement.getContent())),
                    cacheWindowBytes,
                    flushTail
            );
            replacement.setContent(replacementParts[0]);
            session.setPendingReplacementTail(replacementParts[1]);
            session.setLastReplacementContent(nullToEmpty(fullReplacement.getContent()));
        }

        return trimmed;
    }

    private static String safeContentInfo(ModerateV2Response response) {
        if (response == null || response.getResult() == null || response.getResult().getContentInfo() == null) {
            return "";
        }
        return response.getResult().getContentInfo();
    }

    private static MessageV2 getModerateReplacementMessage(ModerateV2Response response) {
        if (response == null
                || response.getResult() == null
                || response.getResult().getDecision() == null
                || response.getResult().getDecision().getDetail() == null
                || response.getResult().getDecision().getDetail().getReplaceDetail() == null) {
            return null;
        }
        return response.getResult().getDecision().getDetail().getReplaceDetail().getReplacement();
    }

    private static ModerateV2Response cloneModerateV2Response(ModerateV2Response response) throws IOException {
        if (response == null) {
            return null;
        }
        byte[] raw = OBJECT_MAPPER.writeValueAsBytes(response);
        return OBJECT_MAPPER.readValue(raw, ModerateV2Response.class);
    }

    private static String incrementalStreamString(String previous, String current) {
        current = nullToEmpty(current);
        previous = nullToEmpty(previous);
        if (current.isEmpty()) {
            return "";
        }
        if (previous.isEmpty()) {
            return current;
        }

        int prefixLen = commonPrefixLen(previous, current);
        if (prefixLen >= current.length()) {
            return "";
        }
        return current.substring(prefixLen);
    }

    private static String[] applyModerateStreamCacheWindow(String previousTail, String delta, int cacheWindowBytes, boolean flushTail) {
        String combined = nullToEmpty(previousTail) + nullToEmpty(delta);
        if (combined.isEmpty()) {
            return new String[]{"", ""};
        }
        if (flushTail || cacheWindowBytes <= 0) {
            return new String[]{combined, ""};
        }
        return splitModerateStreamTail(combined, cacheWindowBytes);
    }

    private static String[] splitModerateStreamTail(String content, int cacheWindowBytes) {
        if (content == null || content.isEmpty() || cacheWindowBytes <= 0) {
            return new String[]{nullToEmpty(content), ""};
        }

        int idx = content.length();
        int heldBytes = 0;
        while (idx > 0 && heldBytes < cacheWindowBytes) {
            int codePoint = content.codePointBefore(idx);
            int charCount = Character.charCount(codePoint);
            String rune = content.substring(idx - charCount, idx);
            idx -= charCount;
            heldBytes += rune.getBytes(StandardCharsets.UTF_8).length;
        }
        if (idx < 0) {
            idx = 0;
        }
        return new String[]{content.substring(0, idx), content.substring(idx)};
    }

    private static ModerateV2Response emptyIncrementalModerateStreamResponse(ModerateV2Response base) throws IOException {
        if (base == null) {
            return null;
        }
        ModerateV2Response empty = cloneModerateV2Response(base);
        if (empty == null) {
            return null;
        }
        if (empty.getResult() != null) {
            empty.getResult().setContentInfo("");
        }
        MessageV2 replacement = getModerateReplacementMessage(empty);
        if (replacement != null) {
            replacement.setContent("");
        }
        return empty;
    }

    private static void debugLogModerateStreamMessage(boolean enabled, String stage, MessageV2 message) {
        if (!enabled) {
            return;
        }
        System.out.printf("[llmshield][stream debug] %s content=%s%n", stage, marshalModerateStreamDebugMessage(message));
    }

    private static void debugLogModerateStreamResult(boolean enabled, String stage, ModerateV2Response response) {
        if (!enabled) {
            return;
        }
        String contentInfo = response == null ? "" : safeContentInfo(response);
        String replacement = response == null || getModerateReplacementMessage(response) == null
                ? ""
                : nullToEmpty(getModerateReplacementMessage(response).getContent());
        System.out.printf("[llmshield][stream debug] %s content_info=\"%s\" replacement=\"%s\"%n", stage, contentInfo, replacement);
    }

    private static String marshalModerateStreamDebugMessage(MessageV2 message) {
        if (message == null) {
            return "null";
        }
        try {
            Map<String, Object> payload = new java.util.LinkedHashMap<String, Object>();
            payload.put("role", message.getRole());
            payload.put("content", message.getContent());
            payload.put("content_type", message.getContentType());
            if (message.getMultiPart() != null && !message.getMultiPart().isEmpty()) {
                payload.put("multi_part", message.getMultiPart());
            }
            return OBJECT_MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            return "\"" + nullToEmpty(message.getContent()) + "\"";
        }
    }

    private static int commonPrefixLen(String left, String right) {
        int leftOffset = 0;
        int rightOffset = 0;
        int matchedChars = 0;
        while (leftOffset < left.length() && rightOffset < right.length()) {
            int leftCodePoint = left.codePointAt(leftOffset);
            int rightCodePoint = right.codePointAt(rightOffset);
            if (leftCodePoint != rightCodePoint) {
                break;
            }
            int leftChars = Character.charCount(leftCodePoint);
            int rightChars = Character.charCount(rightCodePoint);
            if (leftChars != rightChars) {
                break;
            }
            matchedChars += leftChars;
            leftOffset += leftChars;
            rightOffset += rightChars;
        }
        return matchedChars;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 流式生成接口
     * <p>
     * 注意：使用完 GenerateStreamV2Response 后必须调用 close() 方法释放连接，
     * 建议使用 try-with-resources 方式：
     * <pre>
     * try (GenerateStreamV2Response resp = client.GenerateV2Stream(request)) {
     *     // 读取 resp.getReader()
     * }
     * </pre>
     *
     * @param request 生成请求对象
     * @return 流式响应对象，使用后必须 close
     * @throws Exception 网络请求时发生错误
     */
    public GenerateStreamV2Response GenerateV2Stream(GenerateStreamV2Request request) throws Exception {
        if (request == null) {
            request = new GenerateStreamV2Request();
        }

        String requestBody = OBJECT_MAPPER.writeValueAsString(request);
        URIBuilder uriBuilder = new URIBuilder(url + "/v2/generate");
        uriBuilder.addParameter("Action", "Generate");
        uriBuilder.addParameter("Version", "2025-08-31");
        URI uri = uriBuilder.build();
        HttpPost httpPost = new HttpPost(uri);
        httpPost.setHeader("Content-Type", CONTENT_TYPE_HEADER);
        httpPost.setEntity(new StringEntity(requestBody, StandardCharsets.UTF_8));

        signRequest(httpPost, uri, "Generate");

        CloseableHttpResponse response = httpClient.execute(httpPost);
        try {
            int statusCode = response.getCode();

            if (statusCode != 200) {
                String responseBody = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                throw new IOException("HTTP request failed with status code: " + statusCode + ", response: " + responseBody);
            }

            // 注意：response 需要传递给调用者，正常返回路径不关闭
            // 调用者必须通过 GenerateStreamV2Response.close() 来释放资源
            if (response.getEntity() == null) {
                throw new IOException("Response entity is null");
            }
            return new GenerateStreamV2Response(response.getEntity().getContent(), response);
        } catch (Exception e) {
            response.close();
            throw e;
        }
    }
}
