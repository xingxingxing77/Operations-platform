package com.dev.mall.admin.ops.repair;

import com.dev.mall.admin.ops.repair.ActionRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动作注册表与网关执行器/验证器的一致性检查（构建期闸）。
 *
 * <p>历史缺口：动作契约此前三处手工同步（{@code actions.yaml}、网关执行器分派表、验证器分派表），
 * 注册表指纹只能发现 yaml 变化，没有任何机制断言「每个启用动作都有执行器与验证器」——
 * 漏配要到运行期才暴露（执行入口找不到执行器、验证静默 {@code INCONCLUSIVE}）。
 * 网关启动（{@code OpsRepairGateway#run}）时执行本检查，任何不一致 ⇒ 抛异常拒绝启动（fail-loud）。
 *
 * <p>口径（对齐 {@code actions.yaml} 头注的八态与 readonly 语义）：
 * {@code enabled=true} 且 {@code status != readonly} ⇒ 必须有执行器与验证器；
 * {@code readonly} 格「可检测/可诊断，不提供执行档」⇒ 有执行器反而违约；
 * 执行器/验证器登记的动作名必须都在注册表内（防改名残留成孤儿登记）。
 */
public final class OpsActionConsistency {

    private OpsActionConsistency() {
    }

    /**
     * 返回全部不一致项（空列表 = 通过）；不抛异常，由调用方决定 fail-loud 还是降级。
     *
     * @param registry          动作注册表（真源 {@code document/ops/actions.yaml}）
     * @param executorActions   网关已登记执行器的动作名集合
     * @param verifiableActions 验证器已登记的动作名集合
     */
    public static List<String> check(ActionRegistry registry, Set<String> executorActions,
                                     Set<String> verifiableActions) {
        List<String> problems = new ArrayList<>();
        Set<String> known = new java.util.LinkedHashSet<>();
        for (Map<String, Object> item : registry.list()) {
            String name = String.valueOf(item.get("name"));
            known.add(name);
            boolean enabledFlag = Boolean.TRUE.equals(item.get("enabled"));
            boolean readonly = "readonly".equals(String.valueOf(item.get("status")));
            if (enabledFlag && readonly && executorActions.contains(name)) {
                problems.add("readonly 动作不应有执行器: " + name);
            }
            if (!enabledFlag || readonly) {
                continue;
            }
            if (!executorActions.contains(name)) {
                problems.add("enabled 动作缺执行器: " + name);
            }
            if (!verifiableActions.contains(name)) {
                problems.add("enabled 动作缺验证器: " + name);
            }
        }
        for (String name : executorActions) {
            if (!known.contains(name)) {
                problems.add("执行器登记了未注册动作: " + name);
            }
        }
        for (String name : verifiableActions) {
            if (!known.contains(name)) {
                problems.add("验证器登记了未注册动作: " + name);
            }
        }
        return problems;
    }
}
