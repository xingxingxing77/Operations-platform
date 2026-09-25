package com.dev.mall.portal.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * C 端上传回执（批29 乙组 Q1-d）。
 *
 * <p>🔴 <b>只回对象 key，不回 URL</b>：admin 那份 {@code MinioUploadDto} 回的是
 * {@code endpoint/bucket/objectName} 拼出来的绝对地址，host 指向本机 ⇒ 一旦写进 {@code varchar(1000)}
 * 就"只有上传那台机器能看图"，换环境打不开而且清不掉（洗库属 DDL 级禁令）。
 * 用户 09-25 拍的形态是「库里只存 key、前端拼 base」⇒ 展示端要 {@code mediaBase + key} 自己接
 * （回写登记在前端仓 {@code PC-01}/{@code 04} Q1-f）。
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
