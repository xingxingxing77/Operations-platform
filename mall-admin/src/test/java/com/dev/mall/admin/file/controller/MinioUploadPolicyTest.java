package com.dev.mall.admin.file.controller;

import com.dev.mall.admin.file.controller.MinioController;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 上传入参消毒单测：不依赖 MinIO 服务，随默认 {@code mvn test} 就能跑。
 *
 * <p>两个用例各对应修复前的一个真实缺陷：对象名直接取 {@code file.getOriginalFilename()}
 * （可被目录回溯、可用同名覆盖已有对象），以及 contentType/后缀完全由客户端决定
 * （可把 html 存进公开只读桶）。
 */
class MinioUploadPolicyTest {

    @Test
    void stripsDirectoryPartsFromClientSuppliedName() {
        assertEquals("a.png", MinioController.safeName("C:\\uploads\\a.png"));
        assertEquals("a.png", MinioController.safeName("../../etc/passwd/a.png"));
        // 百分号编码的路径分隔符会被当作非法字符删掉，剩下的串里不可能再出现 .. 段
        assertEquals("..2f..png", MinioController.safeName("..%2f..png"));
        assertEquals("", MinioController.safeName(null));
        assertEquals("", MinioController.safeName("///"));
        // 展示用的名字会被前端当文本渲染，安全字符集之外的一律削掉
        assertEquals("xssonclick1.png", MinioController.safeName("<xss onclick=1>.png"));
    }

    @Test
    void detectsImageTypeByMagicBytesOnly() {
        assertEquals("png", MinioController.detectImageExtension(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0}));
        assertEquals("jpg", MinioController.detectImageExtension(
                new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0, 0, 0, 0, 0, 0, 0}));
        assertEquals("gif", MinioController.detectImageExtension(
                new byte[]{'G', 'I', 'F', '8', '9', 'a', 0, 0, 0, 0, 0, 0}));
        assertEquals("webp", MinioController.detectImageExtension(
                new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'}));
        // 伪装成图片名字的可执行/脚本内容必须判 null：文件名与 contentType 都不参与判定
        assertNull(MinioController.detectImageExtension("<html><script>1</script></html>".getBytes()));
        assertNull(MinioController.detectImageExtension(new byte[]{'M', 'Z', (byte) 0x90, 0x00}));
        assertNull(MinioController.detectImageExtension(new byte[]{'P', 'K', 3, 4}));
        assertNull(MinioController.detectImageExtension(null));
        assertNull(MinioController.detectImageExtension(new byte[]{'G', 'I'}));
    }
}
