package com.dev.mall.portal.member.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.util.ImageThumbnails;
import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.member.dto.MemberUploadDto;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.dev.mall.portal.shared.util.MemberMediaKeys;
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

import java.io.ByteArrayInputStream;

/**
 * C 端会员图片上传，给「评价带图」与「退货凭证」用。此前系统里唯一的上传实现是后台的
 * {@code mall-admin/.../MinioController.java}，而它挂在后台登录态后面，顾客根本传不了图，故另建本口。
 *
 * <p>三处与后台那份<b>刻意不同</b>：
 * <ol>
 *   <li><b>只返回对象 key 不返回 URL</b>（{@link MemberUploadDto}）：库里只存 key，访问 base 由前端拼接；</li>
 *   <li><b>不建桶、不改桶策略</b>：桶与桶策略属现网手工维护的基线，不由代码改动，这里只往既有桶里写；</li>
 *   <li><b>归属只从登录会话取</b>：key 里的 {@code memberId} 段来自 {@code getCurrentMember()}，
 *       这样评价/退货入库时 {@code MemberMediaKeys.assertOwnedKeys(...)} 才拦得住"引用别人的图"。</li>
 * </ol>
 *
 * <p>鉴权形态：portal 服务侧没有登录拦截器，匿名请求由 {@code getCurrentMember()} 抛未登录、
 * 返回统一失败体；经网关时 {@code /member/**} 本就不在免登录名单里，没有额外放行。
 */
@Tag(name = "MemberFileController", description = "C 端会员图片上传")
@Controller
@RequestMapping("/member/file")
public class MemberFileController {
    private static final Logger LOGGER = LoggerFactory.getLogger(MemberFileController.class);

    /** 缩略图变体尺寸：沿用既有媒体命名规则中已存在的 `!cc_350x449` 变体。 */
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
        // 类型判定只看文件头 12 字节的魔数，不采信客户端提供的 contentType 与文件名后缀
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
            // 缩略图变体：MinIO 不做按需缩放，只能在上传时另存一份，键沿用既有媒体命名 `!cc_<w>x<h>.<ext>`。
            // 尽力而为：解不了的格式（如 webp）只是不产出变体，不影响原图。
            String thumbKey = null;
            byte[] thumb = ImageThumbnails.coverCrop(content, realExtension, THUMB_W, THUMB_H);
            if (thumb != null) {
                thumbKey = ImageThumbnails.variantKey(objectName, THUMB_W, THUMB_H, realExtension);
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
}
