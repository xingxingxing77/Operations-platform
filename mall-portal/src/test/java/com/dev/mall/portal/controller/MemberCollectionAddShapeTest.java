package com.dev.mall.portal.controller;

import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.portal.domain.MemberProductCollection;
import com.dev.mall.portal.service.MemberCollectionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批30 N-12：收藏「新增」与「早已收藏」要能区分（契约 {@code mall-agent-web/plan/pc/PC-01} N-12）。
 *
 * <p>🔴 改前的形状是「重复收藏 ⇒ {@code CommonResult.failed()}」：code 500 + 通用文案「操作失败」，
 * 前端拿到的是一次系统错误，只能弹「收藏失败」，而真实语义是「这条早就收藏过了」。
 * 服务层 {@code MemberCollectionServiceImpl.add} 一直就是回 1/0（Mongo 里查得到就不写），
 * 丢掉这个信息的是控制器，所以变异点也在控制器。
 *
 * <p>零容器：收藏存的是 MongoDB，本类只钉响应形状，不打 Mongo —— 真往返在 IT 档另跑。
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
     * 这条是 N-12 的正身：改前在这里回 code:500。摘掉改动（把 else 换回 {@code failed()}）它必须红，
     * 红点就是 code 不再是 200 —— 断言的不是「值没变」，是「业务态不再冒充故障」。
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
