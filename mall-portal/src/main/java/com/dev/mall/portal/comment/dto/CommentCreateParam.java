package com.dev.mall.portal.comment.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.Setter;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;

/**
 * 评价提交参数。
 * memberId/memberNickName/memberIcon 一律服务端取，不接受前端传，防止伪造他人评价。
 */
@Getter
@Setter
@Schema(title = "CommentCreateParam", description = "商品评价提交参数")
public class CommentCreateParam {
    @NotNull
    @Schema(title = "订单项ID")
    private Long orderItemId;

    @NotNull
    @Min(1)
    @Max(5)
    @Schema(title = "评分 1~5")
    private Integer star;

    @Schema(title = "评价内容")
    private String content;

    @Schema(title = "图片地址列表")
    private List<String> pics;
}
