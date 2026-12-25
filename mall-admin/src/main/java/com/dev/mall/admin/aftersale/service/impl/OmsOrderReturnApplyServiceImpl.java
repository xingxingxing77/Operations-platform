package com.dev.mall.admin.aftersale.service.impl;

import com.github.pagehelper.PageHelper;
import com.dev.mall.common.api.CommonResult;
import com.dev.mall.common.api.ResultCode;
import com.dev.mall.common.api.MerchantErrorCode;
import com.dev.mall.common.exception.ApiException;
import com.dev.mall.common.exception.Asserts;
import com.dev.mall.admin.aftersale.dao.OmsOrderReturnApplyDao;
import com.dev.mall.admin.aftersale.dto.OmsOrderReturnApplyResult;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyArbitrateParam;
import com.dev.mall.admin.aftersale.dto.OmsReturnApplyQueryParam;
import com.dev.mall.admin.order.dto.OmsUpdateStatusParam;
import com.dev.mall.admin.order.dto.PortalRefundResult;
import com.dev.mall.admin.shared.client.PortalRefundClient;
import com.dev.mall.mapper.OmsOrderReturnApplyMapper;
import com.dev.mall.mapper.OmsSubOrderMapper;
import com.dev.mall.model.OmsOrderReturnApply;
import com.dev.mall.model.OmsOrderReturnApplyExample;
import com.dev.mall.model.OmsRefundSideEffectFailLog;
import com.dev.mall.admin.aftersale.service.OmsOrderReturnApplyService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.List;

/**
 * 后台退货申请管理：分页查询、按目标状态审核（确认/完成/拒绝）、详情与退款发起。
 * 状态机：0 待处理 / 1 退货中 / 2 已完成 / 3 已拒绝；status 列只有本服务能写。
 */
@Service
public class OmsOrderReturnApplyServiceImpl implements OmsOrderReturnApplyService {
    @Autowired
    private OmsOrderReturnApplyDao returnApplyDao;
    @Autowired
    private OmsOrderReturnApplyMapper returnApplyMapper;
    @Autowired
    private PortalRefundClient portalRefundClient;
    @Autowired
    private OmsSubOrderMapper subOrderMapper;
    /** 会员申诉/平台仲裁时限（小时，默认 48），与 portal 侧同一配置键。 */
    @Value("${mall.merchant.return-appeal-hours:48}")
    private long appealHours = 48;

    @Override
    public List<OmsOrderReturnApply> list(OmsReturnApplyQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum,pageSize);
        return returnApplyDao.getList(queryParam);
    }

    /** 只允许删除已拒绝（status=3）的申请，其余状态的申请删不掉。 */
    @Override
    public int delete(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andIdIn(ids).andStatusEqualTo(3);
        List<OmsOrderReturnApply> deleting = returnApplyMapper.selectByExample(example);
        int rows = returnApplyMapper.deleteByExample(example);
        if (rows > 0 && deleting != null) {
            for (OmsOrderReturnApply apply : deleting) {
                refreshSubIfNeeded(apply.getSubOrderId());
            }
        }
        return rows;
    }

    private void refreshSubIfNeeded(Long subOrderId) {
        if (subOrderId != null) {
            subOrderMapper.refreshRefundStatus(subOrderId);
        }
    }

    /** 按目标状态审核退货申请；返回 0 表示当前状态不允许流转到目标状态。 */
    @Override
    @Transactional
    public int updateStatus(Long id, OmsUpdateStatusParam statusParam) {
        Integer status = statusParam.getStatus();
        if (status == null) {
            Asserts.fail("处理状态不能为空");
        }
        OmsOrderReturnApply returnApply = new OmsOrderReturnApply();
        // 每个目标状态各自允许的合法来源状态（状态定义见 mall.sql：0 待处理 / 1 退货中 / 2 已完成 / 3 已拒绝）。
        List<Integer> legalSourceStatuses;
        if(status.equals(1)){
            //确认退货
            returnApply.setId(id);
            returnApply.setStatus(1);
            returnApply.setReturnAmount(statusParam.getReturnAmount());
            returnApply.setCompanyAddressId(statusParam.getCompanyAddressId());
            returnApply.setHandleTime(new Date());
            returnApply.setHandleMan(statusParam.getHandleMan());
            returnApply.setHandleNote(statusParam.getHandleNote());
            legalSourceStatuses = List.of(0);
        }else if(status.equals(2)){
            //完成退货
            returnApply.setId(id);
            returnApply.setStatus(2);
            returnApply.setReceiveTime(new Date());
            returnApply.setReceiveMan(statusParam.getReceiveMan());
            returnApply.setReceiveNote(statusParam.getReceiveNote());
            // 这里是「会员没填单号」时的后台补录口（会员自己填的入口在 C 端 POST /returnApply/{id}/express）。
            // 只作补录：后台手工点一下已签收不构成退款放行的第二道凭证，所以这里的值只写库，
            //    不附加「填了就放行退款」的额外语义——退款校验读的是同一列。
            returnApply.setCompany(statusParam.getCompany());
            returnApply.setCompanyNo(statusParam.getCompanyNo());
            legalSourceStatuses = List.of(0, 1);
        }else if(status.equals(3)){
            //拒绝退货
            returnApply.setId(id);
            returnApply.setStatus(3);
            returnApply.setHandleTime(new Date());
            returnApply.setHandleMan(statusParam.getHandleMan());
            returnApply.setHandleNote(statusParam.getHandleNote());
            legalSourceStatuses = List.of(0);
        }else{
            return 0;
        }
        // 条件更新（状态门 + 幂等）：按 id 加来源状态过滤，而不是只按 id 无条件覆盖。
        //   只按 id 覆盖的话任何状态都能被再次改写，重复调用还会把 handle_time / receive_time 刷成新时刻；
        //   若三支一律限定来源 status = 0 又会堵死合法链：确认退货写成 1 之后，「完成退货」再点就命中 0 行，
        //   而这张表的 status 只有这里能写（portal 侧只写 refund_*，见 PortalPaymentDao.xml），
        //   C 端 updateExpress 依赖的 1 与退款校验依赖的 2 之间就永远接不上。所以每支只认自己的合法来源。
        //   注意 0 直接完成（跳过确认）也是合法来源：它就是给「会员没走 C 端填单号」那批单走后台补录用的
        //   （补录只写 company/company_no，退款校验读同一列）。
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andIdEqualTo(id).andStatusIn(legalSourceStatuses);
        int rows = returnApplyMapper.updateByExampleSelective(returnApply, example);
        if (rows > 0) {
            OmsOrderReturnApply latest = returnApplyMapper.selectByPrimaryKey(id);
            if (latest != null) {
                refreshSubIfNeeded(latest.getSubOrderId());
            }
        }
        return rows;
    }

    @Override
    public OmsOrderReturnApplyResult getItem(Long id) {
        return returnApplyDao.getDetail(id);
    }

    /**
     * 转调 mall-portal 的内部接口执行退款。
     *
     * <p>不在本服务里直连支付宝，是因为通道凭据（应用私钥）只配在 portal 一处；
     * 这里再配一份就变成两把钥匙要同步轮换。
     *
     * <p>失败响应是 {@code HTTP 200 + body code} 形态，Feign 不会因此抛异常 ——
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

    @Override
    public List<OmsOrderReturnApply> listByMerchant(Long merchantId, OmsReturnApplyQueryParam queryParam,
                                                    Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum, pageSize);
        return returnApplyDao.getMerchantList(queryParam, merchantId);
    }

    @Override
    public OmsOrderReturnApply getMerchantItem(Long merchantId, Long id) {
        OmsOrderReturnApply apply = returnApplyDao.selectByMerchantAndId(id, merchantId);
        if (apply == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return apply;
    }

    @Override
    @Transactional
    public int updateMerchantStatus(Long merchantId, Long id, OmsUpdateStatusParam statusParam) {
        OmsOrderReturnApply owned = returnApplyDao.selectByMerchantAndId(id, merchantId);
        if (owned == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        if (statusParam == null || statusParam.getStatus() == null) {
            Asserts.fail("处理状态不能为空");
        }
        Integer status = statusParam.getStatus();
        OmsOrderReturnApply update = new OmsOrderReturnApply();
        update.setId(id);
        List<Integer> legalSourceStatuses;
        if (status == 1) {
            update.setStatus(1);
            update.setReturnAmount(statusParam.getReturnAmount());
            update.setCompanyAddressId(statusParam.getCompanyAddressId());
            update.setHandleTime(new Date());
            update.setHandleMan(statusParam.getHandleMan());
            update.setHandleNote(statusParam.getHandleNote());
            legalSourceStatuses = List.of(0);
        } else if (status == 2) {
            update.setStatus(2);
            update.setReceiveTime(new Date());
            update.setReceiveMan(statusParam.getReceiveMan());
            update.setReceiveNote(statusParam.getReceiveNote());
            update.setCompany(statusParam.getCompany());
            update.setCompanyNo(statusParam.getCompanyNo());
            legalSourceStatuses = List.of(0, 1);
        } else if (status == 3) {
            update.setStatus(3);
            update.setHandleTime(new Date());
            update.setHandleMan(statusParam.getHandleMan());
            update.setHandleNote(statusParam.getHandleNote());
            legalSourceStatuses = List.of(0);
        } else {
            return 0;
        }
        int rows = returnApplyDao.updateStatusOwned(update, merchantId, legalSourceStatuses);
        if (rows == 0) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_STATUS_CONFLICT);
        }
        refreshSubIfNeeded(owned.getSubOrderId());
        return rows;
    }

    @Override
    public PortalRefundResult refundByMerchant(Long merchantId, Long id, String operator) {
        OmsOrderReturnApply owned = returnApplyDao.selectByMerchantAndId(id, merchantId);
        if (owned == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        return refund(id, operator);
    }

    /**
     * 平台仲裁不包本地事务：状态更新必须先提交，随后 Feign 调 portal 才能读到 status=2/3；
     * 若远程退款失败，仲裁结果已落库，可按退款重试入口继续处理。
     */
    @Override
    public PortalRefundResult arbitrate(Long id, OmsReturnApplyArbitrateParam param) {
        OmsOrderReturnApply apply = returnApplyMapper.selectByPrimaryKey(id);
        if (apply == null) {
            throw new ApiException(MerchantErrorCode.MERCHANT_RESOURCE_NOT_FOUND);
        }
        if (!Integer.valueOf(3).equals(apply.getStatus())) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_STATUS_CONFLICT);
        }
        if (apply.getAppealTime() == null || apply.getArbitrateResult() != null) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_STATUS_CONFLICT);
        }
        long limitMillis = Math.max(0, appealHours) * 3600_000L;
        if (System.currentTimeMillis() - apply.getAppealTime().getTime() > limitMillis) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_ARBITRATION_EXPIRED);
        }
        boolean approve = param == null || param.getApprove() == null || param.getApprove();
        String note = param == null ? null : param.getNote();
        Date now = new Date();
        OmsOrderReturnApply update = new OmsOrderReturnApply();
        update.setStatus(approve ? 2 : 3);
        update.setArbitrateResult(approve ? "APPROVE" : "REJECT");
        update.setHandleTime(now);
        update.setHandleMan("platform-arbitrate");
        update.setHandleNote(note);
        if (approve) {
            update.setStatus(2);
            update.setReceiveTime(now);
        }
        int rows = returnApplyDao.arbitrateCas(update, id);
        if (rows == 0) {
            throw new ApiException(MerchantErrorCode.RETURN_APPLY_STATUS_CONFLICT);
        }
        refreshSubIfNeeded(apply.getSubOrderId());
        if (approve) {
            return refund(id, "platform-arbitrate");
        }
        return null;
    }

    @Override
    public List<OmsRefundSideEffectFailLog> listSideEffectFailLogs(Integer status, int limit) {
        CommonResult<List<OmsRefundSideEffectFailLog>> result =
                portalRefundClient.listSideEffectFailLogs(status, limit);
        if (result == null) {
            Asserts.fail("退款副作用失败账接口无响应");
        }
        if (result.getCode() != ResultCode.SUCCESS.getCode()) {
            Asserts.fail(result.getMessage());
        }
        return result.getData();
    }

    @Override
    public int retrySideEffectFailLog(Long id) {
        CommonResult<Integer> result = portalRefundClient.retrySideEffectFailLog(id);
        if (result == null) {
            Asserts.fail("退款副作用重试接口无响应");
        }
        if (result.getCode() != ResultCode.SUCCESS.getCode()) {
            Asserts.fail(result.getMessage());
        }
        return result.getData() == null ? 0 : result.getData();
    }
}
