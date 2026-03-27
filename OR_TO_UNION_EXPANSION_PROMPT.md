# OR_TO_UNION 扩展实现 Prompt

```text
你在仓库 `D:\workspace\h2database` 中工作。请基于当前已有的 OR -> UNION 实现继续扩展语义覆盖范围，并直接完成代码修改、测试补充、验证和文档输出。

任务目标
1. 仍然只支持单表查询，不支持 join / nested join / view。
2. 在单表前提下，将 OR -> UNION 的适用范围扩展到：
   - `COUNT(*)` / `COUNT(1)` 等聚合查询
   - `GROUP BY`
   - `HAVING`
   - `ORDER BY`
   - 顶层 OR 的 branch 中包含 AND 的情况
3. 必须支持这类语句：
   - `SELECT count(1) FROM table WHERE (fielda = 'a' AND fieldb = 'b') OR fieldc = 'c'`
4. 这一阶段只支持“WHERE 根节点是 OR”的情况。
   - 允许 `(A AND B) OR C`
   - 不要做 `(A OR B) AND C` 这类分配律展开
5. 保持当前已经修好的 rewritten query 执行路径，不要回退：
   - `rewrittenQuery` 的 union 执行代理
   - direct execution path
   - rewrite 场景下 `prepareJoinBatch()` / `getJoinBatch()` 的保护

关键语义约束
1. 不允许直接把最终结果行做 `UNION`，否则会错误去重。
2. 必须按“物理行去重”而不是“结果值去重”保持 OR 的语义。
3. 推荐使用 `_ROWID_` 做单表行身份集合 rewrite。
4. 推荐把原查询改写成：
   - 外层保留原始 `SELECT ... FROM ... [GROUP BY ...] [HAVING ...] [ORDER BY ...]`
   - 只把 `WHERE OR_EXPR` 替换成 `_ROWID_ IN (branch1 UNION branch2 ...)`
5. branch 内的 AND 条件原样保留，不做归一化展开。

推荐实现方向
1. 在 `Select.java` 中重构现有 rewrite 逻辑，不要只支持简单 flat select。
2. 将当前“直接拼多个 branch SELECT 再 UNION”的方式，升级为“行集合 rewrite”：
   - 原始：
     `SELECT ... FROM T WHERE OR_EXPR [GROUP BY ...] [HAVING ...] [ORDER BY ...]`
   - 改写：
     `SELECT ... FROM T WHERE T._ROWID_ IN (
         SELECT T._ROWID_ FROM T WHERE BRANCH_1
         UNION
         SELECT T._ROWID_ FROM T WHERE BRANCH_2
         ...
     ) [GROUP BY ...] [HAVING ...] [ORDER BY ...]`
3. 生成 rewritten outer SQL 时，不要直接用 `getSQL(expressions.toArray(...))` 拼最终 select list，因为这会把隐藏列一起带出来。
4. 外层 SQL builder 需要正确处理：
   - visible select list
   - table alias
   - index hints
   - `GROUP BY`
   - `HAVING`
   - `ORDER BY`
   - 如实现成本可控，也处理 `LIMIT/OFFSET`
5. 如果 `ROWID` setting 关闭，或当前表不适合 `_ROWID_` rewrite，则直接放弃 rewrite。

建议拆分的 helper
1. `tryRewriteOrToUnion()`：只负责资格判断与调度
2. `buildRowIdUnionBranchSQL(TableFilter filter, Expression branch)`
3. `buildRowIdUnionSQL(TableFilter filter, ArrayList<Expression> branches)`
4. `buildRewrittenOuterSQL(...)`
5. 如有必要，再拆：
   - visible select list builder
   - from builder
   - group/having/order builder

成本模型要求
1. 不要只拿 branch cost 之和做最终判断。
2. 必须直接构造完整 rewritten query，然后 `prepareQuery(rewrittenSql)`，使用 rewritten query 的真实 `getCost()`。
3. 必须获取原 query 的真实 `getCost()` 作为基线。
4. 只有当 rewritten SQL 的 cost 严格优于原 SQL 时，才允许启用 rewrite。
   - 至少满足：`rewrittenCost < originalCost`
   - 如果你认为需要额外 penalty，也只能在“严格优于原始 cost”的前提下再使用
5. 如果 rewritten cost 与 original cost 持平、更差、或无法稳定获取，则放弃 rewrite。
6. 请在实现和文档里明确说明：rewrite 的前提不仅是语义可改写，还必须是 cost 更优。

测试要求
请在 `h2/src/test/org/h2/test/db/TestOptimizations.java` 中补充至少这些测试：

1. `COUNT + AND branch`
   - `SELECT count(1) FROM test WHERE (a = 1 AND b = 2) OR c = 3`
   - 断言结果正确
   - `EXPLAIN PLAN` 中出现 `UNION`

2. `GROUP BY + HAVING + ORDER BY`
   - `SELECT a, COUNT(*) FROM test WHERE (a = 1 AND b = 2) OR c = 3 GROUP BY a HAVING COUNT(*) >= 1 ORDER BY a`
   - 断言结果正确
   - `EXPLAIN PLAN` 中出现 `UNION`

3. `ORDER BY` 使用非可见列
   - 例如 `SELECT a FROM test WHERE (a = 1 AND b = 2) OR c = 3 ORDER BY b`
   - 防止 builder 错误把隐藏列塞进 select list

4. 重复物理行语义
   - 插入两行值完全相同的数据
   - 验证 rewrite 后 `COUNT(*)` 不能少算

5. 参数化版本
   - `SELECT count(1) FROM test WHERE (a = ? AND b = ?) OR c = ?`
   - 验证参数绑定正确

6. cost gating
   - 至少补一个测试或可验证场景，证明只有 rewritten cost 更优时才会启用 rewrite
   - 如果测试层不便直接断言 cost 数值，至少断言某个 rewrite 不应被启用的场景中 `EXPLAIN PLAN` 不出现 `UNION`

7. 保持现有 trigger once 测试不回退

执行要求
1. 先阅读并理解当前相关实现，再直接修改代码，不要只停留在分析。
2. 修改后进行最小可行验证；如果完整测试跑不通，要说明阻塞原因，并尽可能做定向验证。
3. 不要回退用户现有未提交改动。
4. 所有手工代码编辑必须用 `apply_patch`。

最终文档要求
在全部修改和验证完成后，新增一个 markdown 文档到仓库根目录：

`OR_TO_UNION_EXPANSION_PROCESS.md`

文档必须包含：
1. 需求背景
2. 原有实现边界
3. 这次扩展的语义范围
4. 为什么采用 `_ROWID_ IN (subquery union ...)` 方案
5. 关键语义保证点
6. cost gating 设计与为什么必须要求 rewritten cost 更优
7. 代码修改点
8. 测试设计与新增用例
9. 实际验证结果
10. 当前仍未支持的边界
11. 本次修改过程中的关键判断和取舍

最终回复要求
1. 先给出修改结果摘要
2. 列出关键改动文件
3. 列出测试与验证结果
4. 明确说明生成的 markdown 文档路径
```
