package com.dev.mall.admin.file.service;

import com.dev.mall.admin.file.dto.OssCallbackResult;
import com.dev.mall.admin.file.dto.OssPolicyResult;

import jakarta.servlet.http.HttpServletRequest;

/**
 * oss上传管理Service
 */
public interface OssService {
    /**
     * oss上传策略生成
     */
    OssPolicyResult policy();
    /**
     * oss上传成功回调
     */
    OssCallbackResult callback(HttpServletRequest request);
}
