import com.fasterxml.jackson.databind.ObjectMapper;
import com.byteplus.llmshield.*;
import java.util.Arrays;
import java.util.List;

public class StreamE2E {
    // 自测环境 (BP Test)，与 Python tests/test.py 保持一致。
    private static final String HOST = "https://ap-southeast-1.sdk.access-bp-test.llm-shield.omni-shield.ai";
    private static final String AK = "AKAPMmYzMDU5ZDE1OWE3NDM2M2JiOTk1MjEzMWFkOTQ0NzI";
    private static final String SK = "WkdFd1ptWTRNMlF5TWpKak5HSmtNMkk0WkRWbU9XVTVOMlE0T1ROalkyRQ==";
    private static final String APP_ID = "app-dbu6vuugo8vjamn8bk10";
    private static final String REGION = "ap-southeast-1";
    private static final int CHUNK_SIZE = 12; // Unicode 码点数；SDK 送检窗口仍使用其原有长度语义。
    private static final int SLEEP_MILLIS = 3;
    private static final boolean ENABLE_ADVANCED_MODE = true;
    private static final int REVIEW_CHUNK_BYTES = CHUNK_SIZE;
    private static final long TIMEOUT_MILLIS = 60000;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LONG_TEXT =
            "日本 This is a long piece of English 日本 text that we use for testing the stream moderation capability of the SDK. "
            + "The text is intentionally long enough to be split into multiple chunks so that the ModerateV2StreamSession "
            + "can process each segment sequentially with use_stream flags indicating intermediate versus final chunks. "
            + "We keep adding more filler content here to ensure the total length comfortably exceeds several times the "
            + "chunk size configured above. This paragraph continues with additional words to make sure the buffer is well "
            + "filled and the streaming logic has plenty of data to work through end to end without hitting any short-input edge case. "
            + "Here is yet another sentence to pad the input further so we get numerous round trips between client and server. "
            + "Filler filler filler content content content more words words words and more sentences to keep the chunks coming.";

    private static ModerateV2StreamSession newStreamSession() {
        ModerateV2StreamSession session = new ModerateV2StreamSession();
        session.setEnableAdvancedMode(ENABLE_ADVANCED_MODE);
        session.setSendWindowBytes(REVIEW_CHUNK_BYTES);
        return session;
    }

    private static MessageV2 message(String role, String content) {
        MessageV2 message = new MessageV2();
        message.setRole(role);
        message.setContent(content);
        message.setContentType(ContentTypeV2.TEXT);
        return message;
    }

    private static MessageV2 getReplacement(ModerateV2Response response) {
        if (response == null || response.getResult() == null || response.getResult().getDecision() == null
                || response.getResult().getDecision().getDetail() == null
                || response.getResult().getDecision().getDetail().getReplaceDetail() == null) {
            return null;
        }
        return response.getResult().getDecision().getDetail().getReplaceDetail().getReplacement();
    }

    private static String content(MessageV2 message) {
        return message != null && message.getContent() != null ? message.getContent() : "";
    }

    private static void printClientResponse(int chunkIdx, ModerateV2Response response) throws Exception {
        if (response == null) {
            System.out.printf("[客户端返回] chunk=%d response=null，未触发送检%n", chunkIdx);
            return;
        }
        ModerateV2Result result = response.getResult();
        MessageV2 replacement = getReplacement(response);
        boolean degraded = result != null && result.isDegraded();
        Object decisionType = result != null && result.getDecision() != null
                && result.getDecision().getDecisionType() != null
                ? result.getDecision().getDecisionType().getValue() : null;
        System.out.printf("[客户端返回] chunk=%d 收到响应 hasIncrement=%s degraded=%s decisionType=%s%n",
                chunkIdx, !content(replacement).isEmpty(), degraded, decisionType);
        System.out.printf("[客户端返回] chunk=%d replacement.content=%s%n",
                chunkIdx, MAPPER.writeValueAsString(content(replacement)));
        if (replacement != null && replacement.getMultiPart() != null) {
            for (int idx = 0; idx < replacement.getMultiPart().size(); idx++) {
                MultiPart part = replacement.getMultiPart().get(idx);
                if (part != null) {
                    System.out.printf("[客户端返回] chunk=%d replacement.multi_part[%d].content=%s%n",
                            chunkIdx, idx, part.getContent());
                }
            }
        }
        if (content(replacement).isEmpty()) {
            System.out.printf("[客户端返回] chunk=%d 无 Replacement 增量；首次快照或相邻结果尚未确认新增前缀%n", chunkIdx);
        }
        if (degraded) {
            String requestId = response.getResponseMetadata() != null ? response.getResponseMetadata().getRequestId() : "";
            System.out.printf("[客户端返回] chunk=%d 服务降级 request_id=%s reason=%s%n",
                    chunkIdx, requestId, result.getDegradeReason());
        }
        System.out.printf("[客户端返回] chunk=%d response=%s%n", chunkIdx, MAPPER.writeValueAsString(response));
    }

    private static void moderateStream(ApiClient client) throws Exception {
        ModerateV2StreamSession session = newStreamSession();
        System.out.printf("ModerateV2StreamSession 已初始化: advancedMode=%s reviewChunkBytes=%d chunkSize=%d%n",
                ENABLE_ADVANCED_MODE, REVIEW_CHUNK_BYTES, CHUNK_SIZE);
        List<MessageV2> history = Arrays.asList(
                message("user", "请给我一份十一出行计划"),
                message("system", "你是一个智能助手"),
                message("assistant", "你是一个智能助手"));
        StringBuilder joined = new StringBuilder();
        ModerateV2Response finalResponse = null;
        int responseCount = 0;
        int nilCount = 0;
        int incrementCount = 0;
        for (int start = 0, chunkIdx = 1; start < LONG_TEXT.length(); chunkIdx++) {
            int count = Math.min(CHUNK_SIZE, LONG_TEXT.codePointCount(start, LONG_TEXT.length()));
            int end = LONG_TEXT.offsetByCodePoints(start, count);
            long useStream = end == LONG_TEXT.length() ? 2 : 1;
            ModerateV2Request request = new ModerateV2Request();
            request.setScene(APP_ID);
            request.setUseStream(useStream);
            request.setMessage(message("assistant", LONG_TEXT.substring(start, end)));
            request.setHistory(history);
            System.out.printf("[客户端发送] chunk=%d useStream=%d content=%s%n",
                    chunkIdx, useStream, MAPPER.writeValueAsString(request.getMessage().getContent()));
            ModerateV2Response response;
            try {
                response = client.ModerateStream(request, session);
            } catch (Exception error) {
                throw new Exception("chunk=" + chunkIdx + " ModerateStream failed: " + error.getMessage(), error);
            }
            printClientResponse(chunkIdx, response);
            if (response == null) {
                nilCount++;
            } else {
                responseCount++;
                ResponseMetadata metadata = response.getResponseMetadata();
                if (metadata != null && metadata.getError() != null
                        && ((metadata.getError().getCode() != null && !metadata.getError().getCode().isEmpty())
                        || metadata.getError().getCodeN() != 0)) {
                    throw new Exception("chunk=" + chunkIdx + " server error: " + MAPPER.writeValueAsString(metadata.getError()));
                }
                String increment = content(getReplacement(response));
                joined.append(increment);
                if (!increment.isEmpty()) {
                    incrementCount++;
                }
            }
            if (useStream == 2) {
                finalResponse = response;
            }
            start = end;
            if (SLEEP_MILLIS > 0) {
                Thread.sleep(SLEEP_MILLIS);
            }
        }
        System.out.println("\n最终审核结果（JSON格式）:");
        System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(finalResponse));
        System.out.printf("[验证统计] responses=%d nilResponses=%d increments=%d%n", responseCount, nilCount, incrementCount);
        System.out.println("[验证] 累计 Replacement 增量: " + joined);
        System.out.println("[验证] EOS 完整 Replacement 快照: " + session.getLastReplacementContent());
        if (getReplacement(finalResponse) == null) {
            throw new Exception("EOS 没有 Replacement，无法验证该场景的增量拼接");
        }
        if (!joined.toString().equals(session.getLastReplacementContent())) {
            throw new Exception("累计 Replacement 增量与 EOS 完整快照不一致");
        }
        if (finalResponse.getResult().isDegraded()) {
            throw new Exception("EOS 服务降级，不能作为正常 Replacement 验证通过");
        }
        if (incrementCount < 2) {
            throw new Exception("只有 " + incrementCount + " 次非空增量，未覆盖多窗口增量输出");
        }
        System.out.println("[验证通过] 多窗口 Replacement 增量拼接与 EOS 完整快照一致");
    }

    public static void main(String[] args) throws Exception {
        Sign.setServiceDev(true);
        ApiClient client = ApiClient.New(HOST, AK, SK, REGION, TIMEOUT_MILLIS, null, 100);
        try {
            System.out.printf("原始长文本: %s%n文本长度: %d 字符%n切分大小: %d 字符%n",
                    LONG_TEXT, LONG_TEXT.codePointCount(0, LONG_TEXT.length()), CHUNK_SIZE);
            System.out.println("============================================================");
            moderateStream(client);
        } catch (Exception error) {
            System.err.println("[验证失败] " + error.getMessage());
            throw error;
        } finally {
            client.Close();
        }
    }
}
