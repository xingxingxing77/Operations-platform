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
 * 全局异常兜底处理：把业务异常与外部依赖故障统一转成 {@link CommonResult} 响应体。
 *
 * <p>刻意只登记明确的异常类型、不加 catch-all：404/405/400 等仍由 Spring 自己返回，保留 HTTP 语义；
 * 过宽的兜底会把它们吞成 200 + code，破坏前端对状态码的判断。
 */
@ControllerAdvice
// 显式排在各服务自己的 advice（portal/admin 的 SaToken advice 是 @Order(0)）之后，
// 这样将来加更宽的 handler 不会把它们的专用响应抢掉
@Order(100)
public class GlobalExceptionHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    /**
     * 外部依赖不可用时给调用方的固定文案。
     * 不带 e.getMessage()：那条里常有连接串、库名、端口，属于要防的信息外泄面。
     */
    private static final String DEPENDENCY_DOWN_MESSAGE = "服务暂时不可用，请稍后重试";

    /**
     * 只兜「外部依赖失败」这一族：DB 连接断、Redis 连不上、下游 HTTP 调用超时/不可达。
     * 改造前它们一路裸抛成 HTTP 500，而前端请求工具是先判 statusCode 是否 2xx 再读 code，
     * 非 2xx 分支里读的 message 在 Boot 默认 include-message=never 下是空的，
     * 用户只看到「请求错误」，后端也拿不到上下文。
     * 刻意不加 catch-all：404/405/400 由 Spring 自己返回，保留 HTTP 语义，
     * 否则诸如「dev 端点开关关闭时 paySuccess 返回 HTTP 404」的场景会被吞成 200 + code。
     *
     * <p>{@code TransientDataAccessResourceException} 是针对"停掉 Redis 容器但端口仍被 Docker 占用"这一场景补上的：
     * 此时 SYN 被黑洞而不是 RST，Lettuce 报的是命令超时（{@code QueryTimeoutException}，本类的子类）
     * 而不是连接失败，原本那三类一个都不匹配，会裸抛 HTTP 500 + Boot 默认错误体。
     * 刻意<b>不</b>收 {@code InvalidDataAccessResourceUsageException}（坏 SQL/语法也在那一支里），
     * 免得把真正的代码缺陷洗成「服务暂时不可用」。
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
