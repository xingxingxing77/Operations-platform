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
    @Override
    public List<OmsOrderReturnApply> list(OmsReturnApplyQueryParam queryParam, Integer pageSize, Integer pageNum) {
        PageHelper.startPage(pageNum,pageSize);
        return returnApplyDao.getList(queryParam);
    }

    /** 只允许删除已拒绝（status=3）的申请，其余状态的申请删不掉。 */
    @Override
    public int delete(List<Long> ids) {
        OmsOrderReturnApplyExample example = new OmsOrderReturnApplyExample();
        example.createCriteria().andIdIn(ids).andStatusEqualTo(3);
        return returnApplyMapper.deleteByExample(example);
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
}
