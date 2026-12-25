package com.dev.mall.admin.file.controller;

import com.dev.mall.common.annotation.MerchantScoped;
import com.dev.mall.common.api.CommonResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.multipart.MultipartFile;

/**
 * 商家面对象存储上传接口（B-MT2 / M2-11）：只暴露上传，不暴露删除。
 *
 * <p>删除口 {@code POST /minio/delete} 留在平台后台由 {@code MinioController} 单独映射；
 * 商家令牌无法通过 {@code /merchant/minio/delete} 删除桶内任意对象。上传对象 key 固定带
 * {@code merchant/{当前商家}/} 前缀（在 {@link MinioController#uploadForMerchant} 内构造）。
 */
@Controller
@Tag(name = "MerchantMinioController", description = "商家对象存储上传")
@RequestMapping("/merchant/minio")
@MerchantScoped
public class MerchantMinioController {

    @Autowired
    private MinioController minioController;

    @Operation(summary = "商家上传图片（对象 key 固定带当前商家前缀）")
    @RequestMapping(value = "/upload", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult upload(@RequestPart("file") MultipartFile file) {
        return minioController.uploadForMerchant(file);
    }
}
