package com.dev.mall.portal.member.controller;

import com.dev.mall.portal.member.controller.MemberProductCollectionController;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.portal.member.domain.MemberProductCollection;
import com.dev.mall.portal.member.service.MemberCollectionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 收藏接口的响应形状：首次收藏与「早已收藏」必须能区分开。
 *
 * <p>改前的形状是「重复收藏 ⇒ {@code CommonResult.failed()}」：code 500 + 通用文案「操作失败」，
 * 前端拿到的是一次系统错误，只能弹「收藏失败」，而真实语义是「这条早就收藏过了」。
 * 服务层 {@code MemberCollectionServiceImpl.add} 一直就返回 1/0（Mongo 里查得到就不再写），
 * 丢掉这个信息的是控制器，所以断言也只盯控制器的响应。
 *
 * <p>本类不起容器：收藏数据在 MongoDB，这里只验控制器返回的 code/data/message，
 * 真实的读写往返由集成测试覆盖。
 */
class MemberCollectionAddShapeTest {

    private MemberProductCollectionController controllerReturning(int serviceResult) {
        MemberCollectionService service = mock(MemberCollectionService.class);
        when(service.add(any(MemberProductCollection.class))).thenReturn(serviceResult);
        MemberProductCollectionController controller = new MemberProductCollectionController();
        ReflectionTestUtils.setField(controller, "memberCollectionService", service);
        return controller;
    }

    @Test
    @DisplayName("首次收藏：code=200 且 data=1（新增写进来了）")
    void firstCollectSucceedsWithCountOne() {
        CommonResult<Integer> result = controllerReturning(1).add(new MemberProductCollection());

        assertThat(result.getCode()).isEqualTo(ResultCode.SUCCESS.getCode());
        assertThat(result.getData()).as("data 是「有没有新写入」，不是恒 null").isEqualTo(1);
    }

    /**
     * 重复收藏这一支是改动的核心：改前在这里回 code 500。
     * 把 else 分支换回 {@code failed()}，本条就会失败在「code 不再是 200」上 ——
     * 它断言的不是「值没变」，而是「正常业务态不再冒充系统故障」。
     */
    @Test
    @DisplayName("早已收藏：code 依旧 200 且 data=0（不再冒充系统错误），message 要说清是哪一种")
    void duplicateCollectIsStillSuccessButDistinguishable() {
        CommonResult<Integer> result = controllerReturning(0).add(new MemberProductCollection());

        assertThat(result.getCode())
                .as("重复收藏是正常业务态，不许再走 500 失败体").isEqualTo(ResultCode.SUCCESS.getCode());
        assertThat(result.getData()).as("0 与 1 才是这一批要区分的东西").isEqualTo(0);
        assertThat(result.getMessage()).as("文案不许再用通用的「操作失败」")
                .isNotEqualTo(ResultCode.FAILED.getMessage()).isNotBlank();
    }

    @Test
    @DisplayName("两种结果的 message 必须不同，否则前端还是分不出是哪一种")
    void theTwoMessagesAreNotInterchangeable() {
        String added = controllerReturning(1).add(new MemberProductCollection()).getMessage();
        String existed = controllerReturning(0).add(new MemberProductCollection()).getMessage();

        assertThat(added).isNotEqualTo(existed);
    }
}
