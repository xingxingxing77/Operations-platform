package com.dev.mall.portal.member.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * C 端会员资料上传的回执。
 *
 * <p>只返回对象 key，不返回完整 URL：admin 端的 {@code MinioUploadDto} 返回的是
 * {@code endpoint/bucket/objectName} 拼出的绝对地址，host 绑定部署环境，一旦写进 {@code varchar(1000)}
 * 字段，换环境后地址失效且难以批量修正。因此约定库里只存 key，
 * 展示端用 {@code mediaBase + key} 自行拼接出可访问地址。
 */
@Schema(description = "C 端上传回执（只含对象 key）")
public class MemberUploadDto {

    @Schema(description = "对象 key，形如 member/{memberId}/yyyyMMdd/{32位十六进制}.png；入库与展示都以它为准")
    private String key;

    public MemberUploadDto() {
    }

    public MemberUploadDto(String key) {
        this.key = key;
    }

    public String getKey() {
        return key;
    }

    public void setKey(String key) {
        this.key = key;
    }
}
