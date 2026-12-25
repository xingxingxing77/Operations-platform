package com.dev.mall.portal.shared.util;

import com.dev.mall.common.exception.ApiException;
import com.dev.mall.portal.shared.util.MemberMediaKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * C 端会员图片对象 key 的命名、类型识别与归属校验规则（纯函数测试，不依赖 Spring 与网络）。
 * 规则写在 util 里还必须有调用方接线才构成真实守卫；接线本身由 {@code MemberMediaGuardWiringTest} 验证。
 */
class MemberMediaKeysTest {

    private static final long MEMBER_ID = 8801L;
    private static final Pattern OBJECT_NAME_SHAPE = Pattern.compile(
            "^member/8801/\\d{8}/[0-9a-f]{32}\\.(png|jpg|gif|bmp|webp)$");

    private static String ownKeyOfToday() {
        return MemberMediaKeys.objectName(MEMBER_ID, "png");
    }

    // ===== 服务端命名（对象名由服务端生成，不采用客户端文件名）=====
    @Test
    @DisplayName("命名只由「会话 memberId + 当天日期 + UUID + 魔数扩展名」组成，两次调用必然不同名")
    void objectNameIsServerGenerated() {
        String first = MemberMediaKeys.objectName(MEMBER_ID, "png");
        String second = MemberMediaKeys.objectName(MEMBER_ID, "jpg");
        assertThat(first).matches(OBJECT_NAME_SHAPE);
        assertThat(second).matches(OBJECT_NAME_SHAPE);
        assertThat(first).as("🔴 同名即可覆盖别人已上传的对象 —— 命名必须每次不同").isNotEqualTo(second);
        assertThat(first).doesNotContain("..").startsWith("member/8801/");
    }

    // ===== 按魔数识别五档图片类型（识别集合必须与 admin 侧那份保持一致，漏一档就会出现 png 能传、webp 不能传的不一致）=====
    @Test
    @DisplayName("魔数判类型：五档各认各的头，认不出即 null（不看后缀与 contentType）")
    void detectsImageTypeByMagicBytesOnly() {
        assertThat(MemberMediaKeys.detectImageExtension(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 0, 0, 0, 0, 0})).isEqualTo("png");
        assertThat(MemberMediaKeys.detectImageExtension(
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0, 0, 0, 0, 0, 0, 0})).isEqualTo("jpg");
        assertThat(MemberMediaKeys.detectImageExtension(
                new byte[]{'G', 'I', 'F', '8', '9', 'a', 0, 0, 0, 0, 0, 0})).isEqualTo("gif");
        assertThat(MemberMediaKeys.detectImageExtension(
                new byte[]{'B', 'M', 0, 0})).isEqualTo("bmp");
        assertThat(MemberMediaKeys.detectImageExtension(
                new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'})).isEqualTo("webp");
        // 伪装成图片的可执行/脚本/压缩包内容必须判 null：桶是公开只读的
        assertThat(MemberMediaKeys.detectImageExtension("<svg onload=alert(1)>".getBytes())).isNull();
        assertThat(MemberMediaKeys.detectImageExtension(new byte[]{'M', 'Z', (byte) 0x90, 0})).isNull();
        assertThat(MemberMediaKeys.detectImageExtension(new byte[]{'P', 'K', 3, 4})).isNull();
        assertThat(MemberMediaKeys.detectImageExtension(null)).isNull();
        assertThat(MemberMediaKeys.detectImageExtension(new byte[]{'G', 'I'})).isNull();
        assertThat(MemberMediaKeys.allowedExtensions()).containsExactly("png", "jpg", "gif", "bmp", "webp");
    }

    // ===== 核心守卫：写入库的图片地址必须是本账号自己上传得到的 key =====
    @Test
    @DisplayName("放行只给自己上传的 key；任意外链/绝对路径/回溯/大写/带查询串一律拒")
    void onlyOwnUploadedKeysPass() {
        assertThat(MemberMediaKeys.isOwnedKey(ownKeyOfToday(), MEMBER_ID))
                .as("阳性对照：自己刚生成的 key 必须放行，否则后面的「被拒」都没有意义").isTrue();

        List<String> rejected = new java.util.ArrayList<>(List.of(
                "http://evil.example.com/x.png",
                "https://localhost:9000/mall/member/8801/20260925/00000000000000000000000000000000.png",
                "/mall/member/8801/20260925/00000000000000000000000000000000.png",
                "member/8801/../../etc/passwd.png",
                "member/8801/20260925/00000000000000000000000000000000.PNG",           // 大小写敏感是刻意的（服务端只发小写）
                "member/8801/20260925/00000000000000000000000000000000.svg",           // 五档之外
                "member/8801/202699/00000000000000000000000000000000.png",             // 日期段不对形
                "member/8801/20260925/0000000000000000000000000000000.png",            // 十六进制少一位
                ownKeyOfToday() + "?x=1",                                              // 带查询串
                ""));
        rejected.add(null); // List.of 不吃 null，这条单独加
        for (String candidate : rejected) {
            assertThat(MemberMediaKeys.isOwnedKey(candidate, MEMBER_ID))
                    .as("这条不该被当成合法 key：" + candidate).isFalse();
        }
    }

    @Test
    @DisplayName("归属比的是 key 里的 memberId 段：同形状但别人的号 ⇒ 拒（防引用他人已上传的对象）")
    void otherMembersKeyIsRejected() {
        String someoneElses = MemberMediaKeys.objectName(9999L, "png");
        assertThat(MemberMediaKeys.isOwnedKey(someoneElses, 9999L)).isTrue();
        assertThat(MemberMediaKeys.isOwnedKey(someoneElses, MEMBER_ID))
                .as("🔴 只有前缀像就放行 = 谁能猜到别人的 key 就能把那张图挂到自己评价下").isFalse();
    }

    @Test
    @DisplayName("整批校验：一个坏元素就拒整批；没传图（null/空串/空列表）放行")
    void batchGuardRejectsOnFirstBadElement() {
        String own = ownKeyOfToday();
        assertThatCode(() -> MemberMediaKeys.assertOwnedKeys(List.of(own, own), MEMBER_ID)).doesNotThrowAnyException();
        assertThatCode(() -> MemberMediaKeys.assertOwnedKeys(null, MEMBER_ID)).doesNotThrowAnyException();
        assertThatCode(() -> MemberMediaKeys.assertOwnedKeys(List.of(), MEMBER_ID)).doesNotThrowAnyException();
        assertThatCode(() -> MemberMediaKeys.assertOwnedCsv(null, MEMBER_ID)).doesNotThrowAnyException();
        assertThatCode(() -> MemberMediaKeys.assertOwnedCsv("   ", MEMBER_ID)).doesNotThrowAnyException();

        assertThatThrownBy(() -> MemberMediaKeys.assertOwnedKeys(List.of(own, "http://evil/x.png"), MEMBER_ID))
                .isInstanceOf(ApiException.class)
                .hasMessage("图片地址不合法：只允许引用本账号上传的图片");
        assertThatThrownBy(() -> MemberMediaKeys.assertOwnedCsv(own + ",http://evil/x.png", MEMBER_ID))
                .isInstanceOf(ApiException.class);
        assertThatCode(() -> MemberMediaKeys.assertOwnedCsv(own + "," + own, MEMBER_ID)).doesNotThrowAnyException();
    }

    /**
     * 评论图片数量上限由数据库列宽（varchar(1000)）推出，而不是拍一个常数：
     * 一条 key 57 字符，17 条共 985 字符可以通过，18 条共 1043 字符必须拒绝。
     * 边界背景：超长串若漏到入库，MySQL（STRICT_TRANS_TABLES）会抛 "Data too long"，
     * 这类异常刻意不进 {@code GlobalExceptionHandler}，接口会变成无响应体的 HTTP 500。
     */
    @Test
    @DisplayName("超长由列宽（varchar(1000)）挡在入库前：17 张过、18 张拒，且报的是「数量过多」不是「不合法」")
    void overLongKeyListIsRejectedBeforeItHitsTheColumn() {
        List<String> seventeen = new java.util.ArrayList<>();
        for (int i = 0; i < 17; i++) {
            seventeen.add(MemberMediaKeys.objectName(MEMBER_ID, "png"));
        }
        assertThat(MemberMediaKeys.storedChars(seventeen))
                .as("单条 57 字符 + 16 个逗号，离 1000 还差 15 ⇒ 这条是「17 张能过」的资格证明")
                .isEqualTo(17 * 57 + 16);
        assertThatCode(() -> MemberMediaKeys.assertOwnedKeys(seventeen, MEMBER_ID)).doesNotThrowAnyException();

        List<String> eighteen = new java.util.ArrayList<>(seventeen);
        eighteen.add(MemberMediaKeys.objectName(MEMBER_ID, "png"));
        assertThatThrownBy(() -> MemberMediaKeys.assertOwnedKeys(eighteen, MEMBER_ID))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("图片数量过多")
                .hasMessageContaining(String.valueOf(MemberMediaKeys.MAX_STORED_CHARS));
    }

    // ===== 归属段是 19 位超长数字时，不许抛 NumberFormatException =====
    @Test
    @DisplayName("E段-批345：归属段是 19 位超长数字（超 Long 上限）⇒ 判「不是本账号的」而不是 NFE 冒泡（校验面不许 500）")
    void overlongNumericOwnerSegmentIsNotOwnedInsteadOfBlowingUp() {
        String overlong = "member/9999999999999999999/20260101/" + "a".repeat(32) + ".png"; // 19 个 9 > Long.MAX
        assertThatCode(() -> MemberMediaKeys.isOwnedKey(overlong, MEMBER_ID)).doesNotThrowAnyException();
        assertThat(MemberMediaKeys.isOwnedKey(overlong, MEMBER_ID)).isFalse();
        // 正常 key 的判定不受影响（防止守卫把所有人的图都误判成别人的）
        assertThat(MemberMediaKeys.isOwnedKey(MemberMediaKeys.objectName(MEMBER_ID, "png"), MEMBER_ID)).isTrue();
    }
}
