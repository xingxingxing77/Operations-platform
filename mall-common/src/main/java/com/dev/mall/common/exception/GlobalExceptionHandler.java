package com.dev.mall.common.exception;

import com.dev.mall.common.api.CommonResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.validation.BindException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.client.ResourceAccessException;

/**
 * 全局异常处理
 */
@ControllerAdvice
// 显式排在各服务自己的 advice（portal/admin 的 SaToken advice 是 @Order(0)）之后，
// 这样将来加更宽的 handler 不会把它们的专用响应抢掉
@Order(100)
public class GlobalExceptionHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    /**
     * 外部依赖不可用时给调用方的固定文案。
     * 不带 e.getMessage()：那条里常有连接串、库名、端口，正是要防的外泄面（网关侧 B2 已同样处理）
     */
    private static final String DEPENDENCY_DOWN_MESSAGE = "服务暂时不可用，请稍后重试";

    /**
     * 只兜「外部依赖失败」这一族：DB 连接断、Redis 连不上、下游 HTTP 调用超时/不可达。
     * 改前它们一路裸抛成 HTTP 500，而 C 端 `utils/http.ts:98` 是先判 statusCode 是否 2xx 再读 code，
     * 非 2xx 分支里读的 `message` 在 Boot 默认 `include-message=never` 下是空的
     * ⇒ 用户只看到「请求错误」，我们也拿不到上下文。
     * 🔴 **没有加 catch-all**：404/405/400 由 Spring 自己发，保留 HTTP 语义
     * （否则 B1 已实测的「dev 端点门控关掉时 paySuccess 返回 HTTP 404」会被改成 200+code），
     * 逐类登记见 docs/decisions.md D39。
     *
     * 🔴 `TransientDataAccessResourceException` 是 2026-09-22 统一步验 Ⓒ 实测补进来的（缺陷 T-43）：
     * 停掉 redis **容器**时 Docker 仍占着发布端口，SYN 被黑洞而不是 RST，Lettuce 走的是「命令超时」
     * （`QueryTimeoutException`，即本类的子类）而不是「连接失败」⇒ 原来那三类一个都不匹配，
     * 判据 `T-40附带` 当时实测到的是裸 `HTTP 500` + Boot error body。
     * 故意**不**收 `InvalidDataAccessResourceUsageException`（坏 SQL/语法也在那一支里），免得把真 bug 洗成「服务暂时不可用」。
     */
    @ResponseBody
    @ExceptionHandler({DataAccessResourceFailureException.class, RedisConnectionFailureException.class,
            ResourceAccessException.class, TransientDataAccessResourceException.class})
    public CommonResult handleDependencyFailure(Exception e) {
        LOGGER.error("外部依赖不可用 type={}", e.getClass().getName(), e);
        return CommonResult.failed(DEPENDENCY_DOWN_MESSAGE);
    }

    @ResponseBody
    @ExceptionHandler(value = ApiException.class)
    public CommonResult handle(ApiException e) {
        if (e.getErrorCode() != null) {
            return CommonResult.failed(e.getErrorCode());
        }
        return CommonResult.failed(e.getMessage());
    }

    @ResponseBody
    @ExceptionHandler(value = MethodArgumentNotValidException.class)
    public CommonResult handleValidException(MethodArgumentNotValidException e) {
        BindingResult bindingResult = e.getBindingResult();
        String message = null;
        if (bindingResult.hasErrors()) {
            FieldError fieldError = bindingResult.getFieldError();
            if (fieldError != null) {
                message = fieldError.getField()+fieldError.getDefaultMessage();
            }
        }
        return CommonResult.validateFailed(message);
    }

    @ResponseBody
    @ExceptionHandler(value = BindException.class)
    public CommonResult handleValidException(BindException e) {
        BindingResult bindingResult = e.getBindingResult();
        String message = null;
        if (bindingResult.hasErrors()) {
            FieldError fieldError = bindingResult.getFieldError();
            if (fieldError != null) {
                message = fieldError.getField()+fieldError.getDefaultMessage();
            }
        }
        return CommonResult.validateFailed(message);
    }
}
