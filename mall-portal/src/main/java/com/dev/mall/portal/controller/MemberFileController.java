package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.dto.MemberUploadDto;
import com.dev.mall.portal.service.UmsMemberService;
import com.dev.mall.portal.util.MemberMediaKeys;
import io.minio.MinioClient;
import io.minio.ObjectWriteArgs;
import io.minio.PutObjectArgs;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/**
 * C 端会员图片上传（批29 乙组 Q1-a/Q1-b）。给「评价带图」与「退货凭证」用，此前全仓唯一的上传实现是后台的
 * {@code mall-admin/.../MinioController.java}，而它挂在后台登录态后面 ⇒ 顾客根本传不了图。
 *
 * <p>🔴 三处与后台那份<b>刻意不同</b>的：
 * <ol>
 *   <li><b>只回对象 key 不回 URL</b>（{@link MemberUploadDto}，Q1-d「库里只存 key、前端拼 base」）；</li>
 *   <li><b>不建桶、不动桶策略</b> —— admin 那份 {@code :66-78} 的建桶+设策略只在"桶不存在"时执行，
 *       现网策略本身是手工活（卡上明令不许动），这里只往既有桶里写；</li>
 *   <li><b>归属只从会话取</b>：key 里的 {@code memberId} 段来自 {@code getCurrentMember()}，
 *       所以评价/退货入库时那句 {@code MemberMediaKeys.assertOwnedKeys(...)} 才拦得住"引用别人的图"。</li>
 * </ol>
 *
 * <p>⚪ 鉴权形态：portal 服务侧没有拦截器，匿名打进来由 {@code getCurrentMember()} 抛未登录 ⇒
 * 统一失败体；经网关时 {@code /member/**} 本来就不在免登录名单里 ⇒ <b>零新增放行</b>（与批30 那 13 条同一口径）。
 */
@Tag(name = "MemberFileController", description = "C 端会员图片上传")
@Controller
@RequestMapping("/member/file")
public class MemberFileController {
    private static final Logger LOGGER = LoggerFactory.getLogger(MemberFileController.class);

    /** 缩略图变体尺寸：沿用库内既有先例 `!cc_350x449`（`docs/frontend/app.md`「媒体缩略图变体」节，批92 取证）。 */
    private static final int THUMB_W = 350;
    private static final int THUMB_H = 449;

    @Autowired
    private UmsMemberService memberService;
    @Value("${minio.endpoint}")
    private String endpoint;
    @Value("${minio.bucketName}")
    private String bucketName;
    @Value("${minio.accessKey}")
    private String accessKey;
    @Value("${minio.secretKey}")
    private String secretKey;

    @Operation(summary = "上传图片（会员态；返回对象 key，不返回 URL）")
    @RequestMapping(value = "/upload", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult<MemberUploadDto> upload(@RequestPart("file") MultipartFile file) {
        // 身份先取（未登录就在这里抛，连文件头都不必读）
        UmsMember member = memberService.getCurrentMember();
        if (file == null || file.isEmpty()) {
            return CommonResult.validateFailed("文件为空");
        }
        // 🔴 类型判定只看文件头 12 字节的魔数，不吃客户端 contentType 与文件名后缀（T-36 的口径，见 MemberMediaKeys）
        String realExtension;
        try {
            realExtension = MemberMediaKeys.detectImageExtension(file.getInputStream().readNBytes(12));
        } catch (Exception e) {
            LOGGER.error("读取上传文件头失败 member_id={}", member.getId(), e);
            return CommonResult.validateFailed("文件无法解析");
        }
        if (realExtension == null) {
            return CommonResult.validateFailed("只允许上传图片（jpg/png/gif/bmp/webp）");
        }
        String objectName = MemberMediaKeys.objectName(member.getId(), realExtension);
        try {
            MinioClient minioClient = MinioClient.builder()
                    .endpoint(endpoint)
                    .credentials(accessKey, secretKey)
                    .build();
            byte[] content = file.getBytes();
            String contentType = "image/" + ("jpg".equals(realExtension) ? "jpeg" : realExtension);
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(bucketName)
                    .object(objectName)
                    .contentType(contentType)
                    .stream(new ByteArrayInputStream(content), content.length, ObjectWriteArgs.MIN_MULTIPART_SIZE)
                    .build());
            // 缩略图变体（P-10 同族，用户 2026-10-02 拍板取 (a)）：MinIO 不做按需处理 ⇒ 上传时另存一份，
            // 键沿用库内先例 `!cc_<w>x<h>.<ext>`。尽力而为：解不了的格式（如 webp）只是不产出变体，不影响原图。
            String thumbKey = null;
            byte[] thumb = coverCrop(content, realExtension, THUMB_W, THUMB_H);
            if (thumb != null) {
                thumbKey = objectName + "!cc_" + THUMB_W + "x" + THUMB_H + "." + realExtension;
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(bucketName)
                        .object(thumbKey)
                        .contentType(contentType)
                        .stream(new ByteArrayInputStream(thumb), thumb.length, ObjectWriteArgs.MIN_MULTIPART_SIZE)
                        .build());
            }
            LOGGER.info("event=member_file_uploaded member_id={} key={} bytes={} thumb={}",
                    member.getId(), objectName, content.length, thumbKey != null);
            return CommonResult.success(new MemberUploadDto(objectName));
        } catch (Exception e) {
            // 不往前端透传 MinIO 的异常文本（里面带 endpoint 与桶名）
            LOGGER.error("C 端上传失败 member_id={} key={} 异常类型:{}", member.getId(), objectName, e.getClass().getName(), e);
            return CommonResult.failed("图片上传失败，请稍后重试");
        }
    }

    /** 缩略图变体：缩放至覆盖 w×h 后居中裁剪（与库内 `!cc_` 先例同为定尺寸对象）；读/写不了的格式返回 null。 */
    private static byte[] coverCrop(byte[] src, String ext, int w, int h) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(src));
            if (img == null) {
                return null;
            }
            double scale = Math.max((double) w / img.getWidth(), (double) h / img.getHeight());
            int sw = Math.max(w, (int) Math.ceil(img.getWidth() * scale));
            int sh = Math.max(h, (int) Math.ceil(img.getHeight() * scale));
            BufferedImage scaled = new BufferedImage(sw, sh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scaled.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(img, 0, 0, sw, sh, null);
            g.dispose();
            BufferedImage out = scaled.getSubimage((sw - w) / 2, (sh - h) / 2, w, h);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!ImageIO.write(out, ext, bos)) {
                return null;
            }
            return bos.toByteArray();
        } catch (Exception e) {
            LOGGER.warn("缩略图生成失败（跳过变体，不影响原图）ext={} 异常类型:{}", ext, e.getClass().getName());
            return null;
        }
    }
}
