package com.dev.mall.portal.order.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.portal.order.dto.ConfirmOrderResult;
import com.dev.mall.portal.order.dto.OmsOrderDetail;
import com.dev.mall.portal.order.dto.OrderParam;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * 前台订单管理Service
 */
public interface OmsPortalOrderService {
    /**
     * 根据用户购物车信息生成确认单信息
     */
    ConfirmOrderResult generateConfirmOrder(List<Long> cartIds);

    /**
     * 根据提交信息生成订单。
     *
     * @param idempotencyKey 请求头 {@code X-Mall-Order-Idem} 的原值；{@code null}/空白 = 不启用幂等
     *                       （前端当前不带该头）。带键时同一个人 + 同一个键 120 秒内
     *                       只生成一单，重复请求返回 {@code {orderId: 首单id, duplicated: true}}。
     */
    @Transactional
    Map<String, Object> generateOrder(OrderParam orderParam, String idempotencyKey);

    /**
     * 按显式会员 id 列订单，供内部只读接口（如智能客服）使用；C 端那条走登录态，见实现类。
     * 不做授权校验：保护来自 {@code /internal/**} 的内部凭据，调用方必须使用票里解出的 memberId。
     */
    CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize);

    /**
     * 比四参版本多一个 {@code keyword}：按订单号筛选（LIKE，含通配符转义）。
     * 传 null/空白时与四参版本行为完全一致（向后兼容是这条的设计前提）；
     * 会员归属仍只由 {@code memberId} 决定，搜索不会把别人的单搜出来。
     */
    CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize, String keyword);

    /**
     * 结算试算：吃 {@code couponId}/{@code useIntegration}，返回含券与积分抵扣的应付金额。
     * 与下单共用同一段计算，因此这里的 payAmount 与下单后 {@code oms_order.pay_amount} 逐分相等。
     * 只读库、不锁库存、不生成订单；但库存守卫共用，库存不足时试算也给同一条失败，不留两套判断。
     */
    com.dev.mall.portal.order.dto.OrderAmountVo calcAmount(OrderParam orderParam);

    /**
     * 支付成功后的回调
     */
    @Transactional
    Integer paySuccess(Long orderId, Integer payType);

    /**
     * 带"入账来源"的支付成功处理：同一条主体路径，额外记录 {@code source} 以便区分四类来源。
     * 两参版委托到这里并写 {@code unknown}，既有调用方与既有行为不变。
     */
    @Transactional
    Integer paySuccess(Long orderId, Integer payType, String source);

    /**
     * 校验订单存在且属于当前登录会员。
     * paySuccess 同时被支付宝回调复用（那里没有请求上下文），所以校验单独由 C 端入口调用
     */
    void checkOrderOwner(Long orderId);

    /**
     * 自动取消超时订单（不设上限：定时器与 dev 端点全量扫描）
     */
    @Transactional
    Integer cancelTimeOutOrder();

    /**
     * 自动取消超时订单，本轮最多扫描 {@code batchLimit} 单（{@code null} = 不设上限）。
     *
     * <p>受控触发口（注册表 {@code run_timeout_cancel_sweep.params_schema}）声明的 {@code batch_limit}
     * 参数落在这里。其余行为与 {@link #cancelTimeOutOrder()} 相同（逐单 {@code REQUIRES_NEW} +
     * {@code status 0→4} 条件 CAS）。
     *
     * @param batchLimit 本轮批量上限（1~500 由入口校验；{@code null} = 不限）
     */
    @Transactional
    Integer cancelTimeOutOrder(Integer batchLimit);

    /**
     * 取消单个超时订单
     */
    @Transactional
    void cancelOrder(Long orderId);

    /**
     * 取消订单。memberId 非空时把它并进查询条件（HTTP 入口按当前会员取消），
     * 为 null 时保持系统语义（MQ 消费线程没有请求上下文，不能去取当前会员）
     */
    @Transactional
    void cancelOrder(Long orderId, Long memberId);

    /**
     * 发送延迟消息取消订单
     */
    void sendDelayMessageCancelOrder(Long orderId);

    /**
     * 确认收货（存量订单/legacy：父单 status 2→3；新订单只有子单确认，调用本方法会被拒绝）
     */
    void confirmReceiveOrder(Long orderId);

    /**
     * 按子单确认收货（B-MT4）：当前会员拥有父单且子单 status=2，CAS 2→3 后同事务重算父单状态。
     */
    void confirmReceiveSubOrder(Long subOrderId);

    /**
     * 自动确认收货（R3）：扫描超过 {@code oms_order.auto_confirm_day} 的已发货订单，逐单 CAS 推进到已收货。
     * 售后在途、未到期、并发被抢的单跳过；返回实际推进的单数。
     */
    int autoConfirmReceive(int limit);

    /**
     * 分页获取用户订单
     */
    CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize);

    /**
     * 带订单号筛选的订单列表；{@code keyword} 传 null/空白时与三参版本行为完全一致。
     */
    CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize, String keyword);

    /**
     * 订单角标计数：一次给回 {@code all/unpaid/unshipped/received/done/closed} 六个数。
     * 归属只取会话会员 id；已删除的单与 status=5（无效订单）一律不计。
     * 键的含义：unpaid=0 待付款、unshipped=1 待发货、received=2 已发货(待签收)、done=3 已完成、closed=4 已关闭。
     */
    java.util.Map<String, Integer> statusCount();

    /**
     * 根据订单ID获取订单详情
     */
    OmsOrderDetail detail(Long orderId);

    /**
     * 用户根据订单ID删除订单
     */
    void deleteOrder(Long orderId);

    /**
     * 根据orderSn来实现的支付成功逻辑
     */
    @Transactional
    void paySuccessByOrderSn(String orderSn, Integer payType);

    /**
     * 同上一条的带来源重载：支付宝通知与主动查单共用这一条入口，靠 {@code source} 分清是谁落的账。
     */
    @Transactional
    void paySuccessByOrderSn(String orderSn, Integer payType, String source);
}
