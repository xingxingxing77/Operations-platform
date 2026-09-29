package com.dev.mall.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.PmsComment;
import com.dev.mall.service.PmsCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.List;
import java.util.Map;

/**
 * 商品评价审核管理Controller
 */
@Controller
@Tag(name = "AdminCommentController", description = "商品评价审核管理")
@RequestMapping("/comment")
public class AdminCommentController {

    @Autowired
    private PmsCommentService commentService;

    @Operation(summary = "分页查询评价")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<PmsComment>> list(@RequestParam(required = false) Long productId,
                                                     @RequestParam(required = false) Integer showStatus,
                                                     @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize,
                                                     @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum) {
        return CommonResult.success(commentService.list(productId, showStatus, pageSize, pageNum));
    }

    @Operation(summary = "修改评价显示状态：0->不显示；1->显示")
    @RequestMapping(value = "/{id}/status", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult updateStatus(@PathVariable Long id, @RequestParam Integer showStatus) {
        commentService.updateShowStatus(id, showStatus);
        return CommonResult.success(null);
    }

    /**
     * A5 的商品维度聚合读口（pros/cons 计数），FA4 面板用。
     * 数据由 mall-portal 侧按商品**重算**后写入，本口只读 —— 后台没有任何写它的路径。
     */
    @Operation(summary = "商品维度的评价分析聚合（pros/cons 计数）")
    @RequestMapping(value = "/ai-aspect", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<Map<String, Object>>> aiAspect(@RequestParam Long productId) {
        return CommonResult.success(commentService.aiAspects(productId));
    }
}
