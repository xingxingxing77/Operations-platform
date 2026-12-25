package com.dev.mall.admin.content.controller;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.model.CmsHelp;
import com.dev.mall.model.CmsHelpCategory;
import com.dev.mall.admin.content.service.CmsHelpService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 帮助中心（FAQ）管理Controller —— A2.0 落库工装：admin 侧 CRUD（对照 CmsSubjectController 形状）。
 */
@Controller
@Tag(name = "CmsHelpController", description = "帮助中心管理")
@RequestMapping("/help")
public class CmsHelpController {

    @Autowired
    private CmsHelpService helpService;

    @Operation(summary = "获取全部帮助分类")
    @RequestMapping(value = "/category/listAll", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<List<CmsHelpCategory>> listAllCategory() {
        return CommonResult.success(helpService.listAllCategory());
    }

    @Operation(summary = "分页获取帮助条目")
    @RequestMapping(value = "/list", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CommonPage<CmsHelp>> list(@RequestParam(value = "categoryId", required = false) Long categoryId,
                                                  @RequestParam(value = "keyword", required = false) String keyword,
                                                  @RequestParam(value = "pageNum", defaultValue = "1") Integer pageNum,
                                                  @RequestParam(value = "pageSize", defaultValue = "5") Integer pageSize) {
        List<CmsHelp> helpList = helpService.list(categoryId, keyword, pageNum, pageSize);
        return CommonResult.success(CommonPage.restPage(helpList));
    }

    @Operation(summary = "获取帮助条目详情")
    @RequestMapping(value = "/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult<CmsHelp> getItem(@PathVariable("id") Long id) {
        return CommonResult.success(helpService.getItem(id));
    }

    @Operation(summary = "新增帮助条目")
    @RequestMapping(value = "/create", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult create(@RequestBody CmsHelp help) {
        int count = helpService.create(help);
        if (count == 1) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "更新帮助条目")
    @RequestMapping(value = "/update/{id}", method = RequestMethod.POST)
    @ResponseBody
    public CommonResult update(@PathVariable("id") Long id, @RequestBody CmsHelp help) {
        int count = helpService.update(id, help);
        if (count == 1) {
            return CommonResult.success(count);
        }
        return CommonResult.failed();
    }

    @Operation(summary = "删除帮助条目")
    @RequestMapping(value = "/delete/{id}", method = RequestMethod.GET)
    @ResponseBody
    public CommonResult delete(@PathVariable("id") Long id) {
        int count = helpService.delete(id);
        if (count == 1) {
            return CommonResult.success(null);
        }
        return CommonResult.failed();
    }
}
