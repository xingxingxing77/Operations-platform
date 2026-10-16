package com.dev.mall.portal.service;

import com.dev.mall.common.api.CommonPage;
import com.dev.mall.portal.domain.ConfirmOrderResult;
import com.dev.mall.portal.domain.OmsOrderDetail;
import com.dev.mall.portal.domain.OrderParam;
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
     *                       （H5 现在就不带，行为与改前逐字一致）。带键时同一个人 + 同一个键 120 s 内
     *                       只生成一单，重复请求返回 {@code {orderId: 首单id, duplicated: true}}。
     */
    @Transactional
    Map<String, Object> generateOrder(OrderParam orderParam, String idempotencyKey);

    /**
     * 按**显式会员 id** 列订单（A3 智能客服的只读口用；C 端那条走登录态，见实现类）。
     * 🔴 不做授权：保护来自 `/internal/**` 的内部凭据，调用方必须用**票里解出来的** memberId。
     */
    CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize);

    /**
     * 批239 · P-42（G-18）：多一个 {@code keyword} —— 按**订单号**筛（LIKE，含通配符转义）。
     * 🔴 传 null / 空白 = 与四参那条逐字同行为（向后兼容是这条的设计前提）；
     * 会员归属仍只从 {@code memberId} 来 ⇒ 搜索不会把别人的单搜出来。
     */
    CommonPage<OmsOrderDetail> listForMember(Long memberId, Integer status, Integer pageNum, Integer pageSize, String keyword);

    /**
     * 结算试算（批30 N-6）：吃 {@code couponId}/{@code useIntegration}，返回<b>含券与积分抵扣</b>的应付。
     * 🔴 与下单共用同一段计算 ⇒ 这里的 payAmount 与下单后 {@code oms_order.pay_amount} 逐分相等。
     * ⚪ 只读库、不锁库存、不生成订单；但库存守卫共用 ⇒ 库存不足时试算也给同一条失败（不留两套口径）。
     */
    com.dev.mall.portal.domain.OrderAmountVo calcAmount(OrderParam orderParam);

    /**
     * 支付成功后的回调
     */
    @Transactional
    Integer paySuccess(Long orderId, Integer payType);

    /**
     * MO-D104-7b：带**入账来源**的同一条路径（判据 T4 四类来源要在读数上分得开）。
     * 两参版委托到这里并写 {@code unknown} ⇒ 既有调用方与既有行为逐字不变（细化稿 §2 目标 3「只做加法」）。
     */
    @Transactional
    Integer paySuccess(Long orderId, Integer payType, String source);

    /**
     * 校验订单存在且属于当前登录会员。
     * paySuccess 同时被支付宝回调复用（那里没有请求上下文），所以校验单独由 C 端入口调用
     */
    void checkOrderOwner(Long orderId);

    /**
     * 自动取消超时订单（不设上限：定时器与 dev 端点照旧全扫，与改前逐字一致）
     */
    @Transactional
    Integer cancelTimeOutOrder();

    /**
     * 自动取消超时订单，**本轮最多扫描 {@code batchLimit} 单**（{@code null} = 不设上限）。
     *
     * <p>MO-M11 工单 11-5 + 卡 M11 第五件：受控触发口的 {@code batch_limit} —— 注册表
     * {@code run_timeout_cancel_sweep.params_schema} 声明的那枚参数落在这里。其余行为与
     * {@link #cancelTimeOutOrder()} 逐字相同（逐单 {@code REQUIRES_NEW} + {@code status 0→4} 条件 CAS）。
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
     * 确认收货
     */
    void confirmReceiveOrder(Long orderId);

    /**
     * 分页获取用户订单
     */
    CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize);

    /**
     * 批239 · P-42（G-18）：带订单号筛选的订单列表。🔴 {@code keyword} 传 null/空白 = 与三参那条逐字同行为。
     */
    CommonPage<OmsOrderDetail> list(Integer status, Integer pageNum, Integer pageSize, String keyword);

    /**
     * 订单角标计数（批30 N-4）：一次给回 {@code all/unpaid/unshipped/received/done/closed} 六个数。
     * 🔴 归属只取会话会员 id；已删除的单与 status=5（无效订单）一律不数。
     * 键的口径：unpaid=0 待付款、unshipped=1 待发货、received=2 已发货(待签收)、done=3 已完成、closed=4 已关闭。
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
     * MO-D104-7b 同上一条的来源重载：支付宝通知与主动查单共用这一条入口，靠 {@code source} 分清是谁落的账。
     */
    @Transactional
    void paySuccessByOrderSn(String orderSn, Integer payType, String source);
}
