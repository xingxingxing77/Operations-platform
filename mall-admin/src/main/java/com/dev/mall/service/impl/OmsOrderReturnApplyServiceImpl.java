package com.dev.mall.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.dao.OmsOrderReturnApplyDao;
import com.dev.mall.dto.OmsOrderReturnApplyResult;
import com.dev.mall.dto.OmsReturnApplyQueryParam;
import com.dev.mall.dto.OmsUpdateStatusParam;
import com.dev.mall.dto.PortalRefundResult;
import com.dev.mall.feign.PortalRefundClient;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.service.OmsOrderReturnApplyService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;

/**
 * 订单退货管理Service
 */
@Service
public class OmsOrderReturnApplyServiceImpl implements OmsOrderReturnApplyService {
    @Autowired
    private OmsOrderReturnApplyDao returnApplyDao;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private PortalRefundClient portalRefundClient;
    @Override
    public List<OmsOrderReturnApply> list(OmsReturnApplyQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum,pageSize);
        return returnApplyDao.getList(queryParam);
    }

    @Override
    public int delete(List<Long> ids) {
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andIdIn(ids).andStatusEqualTo(3);
        return returnApplyMapper.deleteByExample(example);
    }

    @Override
    @Transactional
    public int updateStatus(Long id, OmsUpdateStatusParam statusParam) {
        Integer status = statusParam.getStatus();
        if (status == null) {
            Asserts.fail("处理状态不能为空");
        }
        OmsOrderReturnApply returnApply = new OmsOrderReturnApply();
        if(status.equals(1)){
            //确认退货
            returnApply.setId(id);
            returnApply.setStatus(1);
            returnApply.setReturnAmount(statusParam.getReturnAmount());
            returnApply.setCompanyAddressId(statusParam.getCompanyAddressId());
            returnApply.setHandleTime(new Date());
            returnApply.setHandleMan(statusParam.getHandleMan());
            returnApply.setHandleNote(statusParam.getHandleNote());
        }else if(status.equals(2)){
            //完成退货
            returnApply.setId(id);
            returnApply.setStatus(2);
            returnApply.setReceiveTime(new Date());
            returnApply.setReceiveMan(statusParam.getReceiveMan());
            returnApply.setReceiveNote(statusParam.getReceiveNote());
            // T-48①：这里是「会员没填单号」的补录口（会员填的口在 C 端 POST /returnApply/{id}/express）。
            // 🔴 只作补录 —— 队列口径明确不许把「后台手工点一下已签收」当成第二道证据的全部，
            //    所以这里的值只写库，不做任何「填了就放行退款」的额外语义：退款门读的是同一列。
            returnApply.setCompany(statusParam.getCompany());
            returnApply.setCompanyNo(statusParam.getCompanyNo());
        }else if(status.equals(3)){
            //拒绝退货
            returnApply.setId(id);
            returnApply.setStatus(3);
            returnApply.setHandleTime(new Date());
            returnApply.setHandleMan(statusParam.getHandleMan());
            returnApply.setHandleNote(statusParam.getHandleNote());
        }else{
            return 0;
        }
        // 🔴 MO-M11 工单 11-2（状态门 + 幂等）：**条件更新** —— 只有「待处理(status=0)」的申请单允许被处理。
        //   原实现 `updateByPrimaryKeySelective` = 只按 id 的**无条件覆盖**：任何状态都能被再次改写，
        //   重复调用还会把 handle_time / receive_time 刷成新时刻（既无状态门、也不幂等）。
        //   SQL 形态照现仓既有守卫（`PortalPaymentDao.xml:14-22`：条件更新 + delete_status=0）。
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andIdEqualTo(id).andStatusEqualTo(0);
        return returnApplyMapper.updateByExampleSelective(returnApply, example);
    }

    @Override
    public OmsOrderReturnApplyResult getItem(Long id) {
        return returnApplyDao.getDetail(id);
    }

    /**
     * 转调 mall-portal 的内部接口执行退款。
     *
     * <p>不在本服务里直连支付宝，是因为通道凭据（应用私钥）只配在 portal 一处；
     * 这里再配一份就变成两把钥匙要同步轮换（D20 的原话理由）。
     *
     * <p>⚠️ 本仓失败体是 {@code HTTP 200 + body code}，Feign 不会因此抛异常 ——
     * 必须读 body 的 code 再决定返回什么。只判 HTTP 状态码的话，
     * 「退款通道未开启」「申请未完成」都会被当成退款成功回给后台，属于最不该出现的那种假成功。
     */
    @Override
    public PortalRefundResult refund(Long id, String operator) {
        CommonResult<PortalRefundResult> result = portalRefundClient.refund(id, operator);
        if (result == null) {
            Asserts.fail("退款接口无响应");
        }
        if (result.getCode() != ResultCode.SUCCESS.getCode()) {
            Asserts.fail(result.getMessage());
        }
        return result.getData();
    }
}
