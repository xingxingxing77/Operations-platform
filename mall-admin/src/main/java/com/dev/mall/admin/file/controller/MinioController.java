package com.dev.mall.admin.file.controller;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.json.JSONUtil;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.context.MerchantContext;
import com.dev.mall.common.util.ImageThumbnails;
import com.dev.mall.admin.file.dto.BucketPolicyConfigDto;
import com.dev.mall.admin.file.dto.MinioUploadDto;
import io.minio.*;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.UUID;

/**
 * MinIO 对象存储管理：图片上传与删除。
 *
 * <p>上传只接受图片（按文件头魔数判定，不信任客户端提交的 contentType 与文件名后缀），
 * 对象名由服务端生成，防止路径穿越与同名覆盖；桶不存在时自动创建并设为公开只读。
 * 上传成功后尽力生成一张固定尺寸的缩略图变体，删除原图时级联删除变体。
 */
@Tag(name = "MinioController", description = "MinIO对象存储管理")
@Controller
@RequestMapping("/minio")
public class MinioController {

    private static final Logger LOGGER = LoggerFactory.getLogger(MinioController.class);

    /** 缩略图变体尺寸，与会员上传接口保持一致（变体对象名带 {@code !cc_350x449} 后缀）。 */
    private static final int THUMB_W = 350;
    private static final int THUMB_H = 449;
    @Value("${minio.endpoint}")
    private String ENDPOINT;
    /**
     * 只影响<b>回显</b>给前端的 host，上传与存储仍走内网 {@code endpoint}；留空则沿用 endpoint。
     * 历史上这个 host 曾被硬编码进业务数据（{@code pms_product.pic}、ES 文档、详情 HTML 里的
     * {@code localhost:9000}），换环境就打不开，修正又属于改业务数据；
     * 此键只约束新上传的回显地址，不影响已入库的旧数据。
     */
    @Value("${minio.public-endpoint:}")
    private String PUBLIC_ENDPOINT;
    @Value("${minio.bucketName}")
    private String BUCKET_NAME;
    @Value("${minio.accessKey}")
    private String ACCESS_KEY;
    @Value("${minio.secretKey}")
    private String SECRET_KEY;

    @Operation(summary = "文件上传")
    @RequestMapping(value = "/upload", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult upload(@RequestPart("file") MultipartFile file) {
        return uploadInternal(file, "");
    }

    /** 商家面上传入口（由 {@code MerchantMinioController} 转发）：对象 key 固定带 merchant/{当前商家}/ 前缀。 */
    public CommonResult uploadForMerchant(MultipartFile file) {
        MerchantContext.Identity identity = MerchantContext.require();
        return uploadInternal(file, "merchant/" + identity.getMerchantId() + "/");
    }

    private CommonResult uploadInternal(MultipartFile file, String keyPrefix) {
        if (file == null || file.isEmpty()) {
            return CommonResult.validateFailed("文件为空");
        }
        // 类型判定只看文件头，不看客户端提交的 contentType 和文件名后缀：
        // 两者都是调用方说了算，放过去就能把一个 .html / .svg 存进公开只读的桶里
        String realExtension;
        try {
            realExtension = detectImageExtension(file.getInputStream().readNBytes(12));
        } catch (Exception e) {
            LOGGER.error("读取上传文件头失败 filename={}", safeName(file.getOriginalFilename()), e);
            return CommonResult.validateFailed("文件无法解析");
        }
        if (realExtension == null) {
            return CommonResult.validateFailed("只允许上传图片（jpg/png/gif/bmp/webp）");
        }
        try {
            //创建一个MinIO的Java客户端
            MinioClient minioClient =MinioClient.builder()
                    .endpoint(ENDPOINT)
                    .credentials(ACCESS_KEY,SECRET_KEY)
                    .build();
            boolean isExist = minioClient.bucketExists(BucketExistsArgs.builder().bucket(BUCKET_NAME).build());
            if (isExist) {
                LOGGER.info("存储桶已经存在！");
            } else {
                //创建存储桶并设置只读权限
                minioClient.makeBucket(MakeBucketArgs.builder().bucket(BUCKET_NAME).build());
                BucketPolicyConfigDto bucketPolicyConfigDto = createBucketPolicyConfigDto(BUCKET_NAME);
                SetBucketPolicyArgs setBucketPolicyArgs = SetBucketPolicyArgs.builder()
                        .bucket(BUCKET_NAME)
                        .config(JSONUtil.toJsonStr(bucketPolicyConfigDto))
                        .build();
                minioClient.setBucketPolicy(setBucketPolicyArgs);
            }
            String filename = safeName(file.getOriginalFilename());
            SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd");
            // 对象名由服务端生成：改前直接用 file.getOriginalFilename() 拼 key，
            // 带 ../ 的文件名能写到桶内任意路径，同名即可覆盖别人已上传的对象。
            // keyPrefix 由入口决定：平台 /minio/upload 为空串；商家面由 uploadForMerchant 传
            // merchant/{上下文 merchantId}/（query/body 自报的 merchantId 不参与）。
            String objectName = keyPrefix + sdf.format(new Date()) + "/" + UUID.randomUUID().toString().replace("-", "")
                    + "." + realExtension;
            // 使用putObject上传一个文件到存储桶中
            byte[] content = file.getBytes();
            String contentType = "image/" + ("jpg".equals(realExtension) ? "jpeg" : realExtension);
            PutObjectArgs putObjectArgs = PutObjectArgs.builder()
                    .bucket(BUCKET_NAME)
                    .object(objectName)
                    .contentType(contentType)
                    .stream(new ByteArrayInputStream(content), content.length, ObjectWriteArgs.MIN_MULTIPART_SIZE).build();
            minioClient.putObject(putObjectArgs);
            // 缩略图变体（与会员上传接口同一套尺寸；MinIO 不做按需缩放，上传时另存一份）。
            // 尽力而为：解不了的格式只是不产出变体，不影响原图。
            byte[] thumb = ImageThumbnails.coverCrop(content, realExtension, THUMB_W, THUMB_H);
            if (thumb != null) {
                minioClient.putObject(PutObjectArgs.builder()
                        .bucket(BUCKET_NAME)
                        .object(ImageThumbnails.variantKey(objectName, THUMB_W, THUMB_H, realExtension))
                        .contentType(contentType)
                        .stream(new ByteArrayInputStream(thumb), thumb.length, ObjectWriteArgs.MIN_MULTIPART_SIZE)
                        .build());
            }
            LOGGER.info("文件上传成功 objectName:{} thumb={}", objectName, thumb != null);
            MinioUploadDto minioUploadDto = new MinioUploadDto();
            minioUploadDto.setName(filename);
            // 回显 host 可由 public-endpoint 覆盖（上传路径仍用内网 endpoint）
            String displayBase = (PUBLIC_ENDPOINT == null || PUBLIC_ENDPOINT.isBlank()) ? ENDPOINT : PUBLIC_ENDPOINT.trim();
            minioUploadDto.setUrl(displayBase + "/" + BUCKET_NAME + "/" + objectName);
            return CommonResult.success(minioUploadDto);
        } catch (Exception e) {
            LOGGER.error("MinIO 上传失败", e);
        }
        return CommonResult.failed();
    }

    /**
     * 只留文件名部分并限制字符集：目录分隔符与 `..` 一律去掉，避免调用方指定桶内路径
     */
    static String safeName(String original) {
        if (original == null) {
            return "";
        }
        String base = original.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        base = base.replaceAll("[^A-Za-z0-9._-]", "");
        return base.length() > 100 ? base.substring(base.length() - 100) : base;
    }

    /**
     * 按文件魔数判图片类型，返回落库用的扩展名；不是识别范围内的图片则返回 null
     */
    static String detectImageExtension(byte[] head) {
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

    private BucketPolicyConfigDto createBucketPolicyConfigDto(String bucketName) {
        BucketPolicyConfigDto.Statement statement = BucketPolicyConfigDto.Statement.builder()
                .Effect("Allow")
                .Principal("*")
                .Action("s3:GetObject")
                .Resource("arn:aws:s3:::"+bucketName+"/*.**").build();
        return BucketPolicyConfigDto.builder()
                .Version("2012-10-17")
                .Statement(CollUtil.toList(statement))
                .build();
    }

    @Operation(summary = "文件删除")
    @RequestMapping(value = "/delete", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult delete(@RequestParam("objectName") String objectName) {
        //对象名参与拼 key，先挡掉目录回溯；上传侧已改成服务端生成 key，这里同步拒绝非本前缀形态
        if (objectName == null || objectName.isBlank() || objectName.contains("..") || objectName.startsWith("/")) {
            return CommonResult.validateFailed("objectName 不合法");
        }
        try {
            MinioClient minioClient = MinioClient.builder()
                    .endpoint(ENDPOINT)
                    .credentials(ACCESS_KEY,SECRET_KEY)
                    .build();
            minioClient.removeObject(RemoveObjectArgs.builder().bucket(BUCKET_NAME).object(objectName).build());
            //级联删除缩略图变体：上传侧对图片另存了一份 `key!cc_WxH.ext`，只删原图会留下孤儿对象。
            //变体删除是尽力而为：原图已删成功则请求仍算成功，变体删失败只记 warn（原图已不在，让前端重试没有意义）。
            //不级联"变体的变体"：objectName 本身含 !cc_ 时就是变体，直接删它即可。
            if (!objectName.contains("!cc_")) {
                int dot = objectName.lastIndexOf('.');
                if (dot >= 0 && dot < objectName.length() - 1) {
                    String extension = objectName.substring(dot + 1);
                    String variantKey = ImageThumbnails.variantKey(objectName, THUMB_W, THUMB_H, extension);
                    try {
                        minioClient.removeObject(RemoveObjectArgs.builder().bucket(BUCKET_NAME).object(variantKey).build());
                    } catch (Exception ve) {
                        LOGGER.warn("缩略图变体删除失败（原图已删，孤儿变体留给对账）objectName:{} variant:{}", objectName, variantKey, ve);
                    }
                }
            }
            return CommonResult.success(null);
        } catch (Exception e) {
            LOGGER.error("MinIO 删除失败 objectName:{}", objectName, e);
        }
        return CommonResult.failed();
    }
}
