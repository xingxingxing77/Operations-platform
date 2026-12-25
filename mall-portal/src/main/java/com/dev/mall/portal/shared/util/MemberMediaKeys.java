package com.dev.mall.portal.shared.util;

import com.dev.mall.common.exception.Asserts;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * C 端会员图片的对象 key 规则。三件事都在这一个类里：
 * ① 由文件头魔数判类型；② 服务端生成 key（不使用客户端文件名）；③ 入库前校验"这串确实是本账号上传出来的 key"。
 *
 * <p>①②与 {@code mall-admin} 的 {@code MinioController} 是同一套形状的两份副本：只看文件头 12 字节判类型，
 * 完全不信任客户端提供的后缀与 contentType。之所以是复制而不是下沉到 {@code mall-common}：
 * 改 mall-common 必须在下游 JVM 全部停止后重新 install 本地 jar，否则 Windows 上在跑的进程懒加载会抛
 * ClassNotFoundException；因此两份副本要一起改，改一处时记得另一处（{@code MemberMediaKeys} 与
 * {@code MinioController} 各一处）。
 *
 * <p>③是这条链路的真正闸门：上传口只收图，但评价/退货的入库字段是客户端自己拼的字符串列表
 * （现状 {@code OmsPortalCommentServiceImpl} 直接 {@code String.join(",", pics)} 原样入库），
 * 不补这道校验，商详页仍能被塞进任意外链图与钓鱼链接。配合"库里只存 key、前端拼 base"的约定，
 * 合法的入库值只有这一种形态：
 * {@code member/<memberId>/<yyyyMMdd>/<32位十六进制>.<五档扩展名>}。
 */
public final class MemberMediaKeys {

    /** 本账号上传出来的 key 一律以 {@code member/<自己的 id>/} 打头 */
    private static final String OWNER_PREFIX = "member/";
    /** 定长形态：归属段 + 日期段 + 服务端 UUID + 魔数判出的扩展名，全部来自 {@link #objectName} */
    private static final Pattern KEY = Pattern.compile(
            "^member/(\\d{1,19})/(\\d{4})(\\d{2})(\\d{2})/([0-9a-f]{32})\\.(png|jpg|gif|bmp|webp)$");
    /** 与 {@link #KEY} 里扩展名那一组保持一致；魔数认不出时兜底用 */
    private static final List<String> ALLOWED_EXTENSIONS = List.of("png", "jpg", "gif", "bmp", "webp");
    /** 落库列的宽度：{@code pms_comment.pics} 与 {@code oms_order_return_apply.proof_pics} 都是 varchar(1000) */
    public static final int MAX_STORED_CHARS = 1000;

    private MemberMediaKeys() {
    }

    /** 服务端命名 key 的唯一出口：完全不使用客户端文件名（带 {@code ../} 的文件名可能写到桶内任意路径，同名即覆盖） */
    public static String objectName(long memberId, String extension) {
        String date = new SimpleDateFormat("yyyyMMdd").format(new Date());
        return OWNER_PREFIX + memberId + "/" + date + "/"
                + UUID.randomUUID().toString().replace("-", "") + "." + extension;
    }

    /** 这串是不是「该会员自己上传出来的 key」——注意归属比对的是 key 里的 memberId 段，不是字符串前缀像不像 */
    public static boolean isOwnedKey(String candidate, long memberId) {
        if (candidate == null) {
            return false;
        }
        Matcher m = KEY.matcher(candidate);
        if (!m.matches()) {
            return false;
        }
        // 归属段正则放宽到 1~19 位，19 位数字可能超过 Long 上限（如全 9），
        // parseLong 会直接抛 NumberFormatException，把一次"不属于你的 key"变成校验面 500。
        // 认不出数字与不匹配同样按"不是本账号的 key"处理。
        try {
            return Long.parseLong(m.group(1)) == memberId;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 入库前的整批校验：任意外链（{@code http(s)://…}）、绝对路径、目录回溯、别人的 key、
     * 带查询串的 URL、扩展名不在五档内，一律拒绝。
     *
     * @param rawCommaSeparated {@code proofPics} 那种"逗号拼好的单串"；null/空白视为"没传图"放行
     */
    public static void assertOwnedCsv(String rawCommaSeparated, long memberId) {
        if (rawCommaSeparated == null || rawCommaSeparated.trim().isEmpty()) {
            return;
        }
        assertOwnedKeys(List.of(rawCommaSeparated.split(",")), memberId);
    }

    /** 逐个校验 key 是否属于该会员，全部通过后再校验合计长度不超过落库列宽。 */
    public static void assertOwnedKeys(List<String> keys, long memberId) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        for (String key : keys) {
            if (!isOwnedKey(key, memberId)) {
                // 不回显被拒的内容：那串可能是别人贴上来的外链，把它原样写进日志/响应等于继续传播
                Asserts.fail("图片地址不合法：只允许引用本账号上传的图片");
            }
        }
        assertFitsStoredColumn(keys);
    }

    /**
     * 合计长度守卫。{@code oms_order_return_apply.proof_pics} 与 {@code pms_comment.pics}
     * 都是 {@code varchar(1000)}，且数据库 {@code sql_mode} 带 {@code STRICT_TRANS_TABLES}：
     * 超长不会被截断，而是直接抛错。
     *
     * <p>超长触发的 {@code DataIntegrityViolationException} 不在 {@code GlobalExceptionHandler} 的映射表里
     * （那里刻意不加兜底 catch-all），客户端只会收到一个没有 {@code code} 的空 500 响应，不知道原因；
     * 所以在这里提前拦下，给出可读的错误信息。
     *
     * <p>这里故意不另设"最多 N 张"的常数：张数上限由列宽除以单条 key 长度算出（当前形态一条 55 字符，约 17 张）。
     * 前端各自的张数限制是产品层约定，不是这道校验。
     */
    private static void assertFitsStoredColumn(List<String> keys) {
        int storedChars = storedChars(keys);
        if (storedChars > MAX_STORED_CHARS) {
            Asserts.fail("图片数量过多：合计 " + storedChars + " 字符，超过 " + MAX_STORED_CHARS
                    + " 上限，请减少张数后重新提交");
        }
    }

    /** 落库那一串的实际长度，即 {@code String.join(",", keys)} 的长度。 */
    public static int storedChars(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        return keys.stream().mapToInt(String::length).sum() + keys.size() - 1;
    }

    /** 扩展名白名单，与 {@link #KEY} 正则里的扩展名分支保持一致，供校验两侧没有写漏。 */
    public static List<String> allowedExtensions() {
        return ALLOWED_EXTENSIONS;
    }

    /**
     * 按文件魔数判图片类型，返回落库用的扩展名；认不出即 {@code null}。
     * 判定只看文件头：contentType 与文件名后缀都由调用方提供、不可信，
     * 放过去就能把一个 .html / .svg 存进公开只读的桶里。
     */
    public static String detectImageExtension(byte[] head) {
        if (head == null || head.length < 4) {
            return null;
        }
        if ((head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G') {
            return "png";
        }
        if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF) {
            return "jpg";
        }
        if (head[0] == 'G' && head[1] == 'I' && head[2] == 'F' && head[3] == '8') {
            return "gif";
        }
        if (head[0] == 'B' && head[1] == 'M') {
            return "bmp";
        }
        if (head.length >= 12 && head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F'
                && head[8] == 'W' && head[9] == 'E' && head[10] == 'B' && head[11] == 'P') {
            return "webp";
        }
        return null;
    }
}
