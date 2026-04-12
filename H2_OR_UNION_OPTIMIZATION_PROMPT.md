# H2 OR -> UNION 优化方案 Prompt

```text
你在仓库 `D:\workspace\h2database` 中工作。请不要直接照搬 Ignite Calcite 的执行器设计，而是参考 Calcite 在“热点查询”和“大结果集”上的处理思路，对当前 H2 的 OR -> UNION 实现做一轮“有限、可落地、低侵入”的优化。直接完成代码修改、测试补充、验证和文档输出。

背景
当前 H2 版本的 OR -> UNION 已经支持：
1. no-`_ROWID_`
2. 单表与 join
3. aggregate / group by / having / order by / distinct
4. 多个 OR groups 的有限 DNF 展开

但它仍有两个明显短板：
1. 热点查询下 prepare/optimize 成本偏高
2. 大结果集、复杂 carrier rewrite 场景下，cost gate 仍然偏乐观

目标
不要把 H2 改造成 Calcite。只做当前架构内可落地的优化，重点解决：
1. rewrite 决策阶段重复 prepare 太多
2. 对大结果集 / 广扫描 / 复杂语义的 rewrite 过于激进
3. branch ordering 和 mode selection 还不够保守

总体原则
1. 不改变当前语义正确性优先级
2. 不回退现有 no-`_ROWID_`、join-aware、多 OR-group rewrite
3. 不引入 H2 私有伪列
4. 不把实现改成依赖 Ignite 或 Calcite 模块
5. 保持 rewrite 仅在 rewritten query 真实成本更优时启用

优化方向

一、降低热点查询的 prepare/optimize 开销
当前 rewrite 过程中，多个环节会重复 `prepareQuery(...)`：
1. branch 排序探测
2. branch 是否命中索引探测
3. original executable SQL 探测
4. rewritten executable SQL 探测

请把这部分优化成“单次分析、多处复用”。

建议实现：
1. 引入一次 rewrite 决策周期内的 probe cache，例如：
   - `RewriteProbe`
   - `BranchProbe`
   - `RewriteProbeCache`
2. cache 内容至少包括：
   - SQL 文本
   - prepared query
   - `getCost()`
   - 是否命中非 scan 索引
3. 同一 branch SQL 不允许在一次 rewrite 分析中被 prepare 两次
4. branch 排序与索引探测必须共享同一份 probe 结果
5. original / rewritten full SQL 的 prepare 结果也要缓存到本轮分析对象里，避免重复 prepare

二、加入“分阶段 gating”，先做便宜判断，再做昂贵判断
参考 Calcite 的思路，不要一上来就把所有 branch/full SQL 都 prepare 一遍。

请把 gating 分成三层：

第一层：纯静态快速拒绝
1. branch/group 数超 cap 直接拒绝
2. 不支持的语义直接拒绝
3. join 数过多时直接拒绝
4. 非顶层可控布尔形态直接拒绝

第二层：轻量启发式拒绝
1. 如果 expanded branch 数接近 cap，且没有 `LIMIT/FETCH`
2. 如果存在 `DISTINCT` / `GROUP BY` / `HAVING` / `ORDER BY`，且 rewrite 只能走 carrier mode
3. 如果所有 branch 的候选过滤列都看起来无法命中更优索引
则直接放弃，不构造完整 rewritten SQL

第三层：真实 prepare + cost compare
1. 只对通过前两层的候选做完整 prepare
2. 比较 original 和 rewritten 的真实 `getCost()`
3. 严格要求 `rewrittenCost < originalCost`

三、加强对大结果集场景的保守策略
参考 Calcite 对 sort / aggregate / spool / exchange 的保守控制思路，在 H2 rewrite 层增加更严格的启用规则。

请新增如下规则：
1. 对 `FlatUnionMode` 与 `CarrierSubqueryMode` 分别设不同门槛
2. `CarrierSubqueryMode` 必须更严格
3. 如果查询同时满足下面多项，默认更保守：
   - 无 `LIMIT/FETCH`
   - 有 `ORDER BY`
   - 有 `DISTINCT`
   - 有 `GROUP BY` / `HAVING`
   - join 查询
   - expanded branch 数较多
4. 在这些场景下，不仅要求 `rewrittenCost < originalCost`
   还要求有“明显更优”的 margin

建议：
1. 新增 `OR_TO_UNION_MIN_COST_IMPROVEMENT_RATIO`
2. 或新增 absolute margin + ratio 双阈值
3. 对 `CarrierSubqueryMode` 使用更严格阈值

示例要求：
1. `FlatUnionMode`：允许较小 margin
2. `CarrierSubqueryMode`：要求更明显的 margin
3. 如果结果可能很大而 rewrite 只是略优，宁可不 rewrite

四、优化 branch ordering
当前 branch 顺序会影响：
1. 前置命中概率
2. `NOT COALESCE(previousOr, FALSE)` 链长度
3. 重复命中行的过滤成本

请把 branch 排序做得更合理，但不能影响语义。

建议顺序：
1. 先按“是否命中非 scan 索引”排序
2. 再按 cost 升序排序
3. 再按 SQL 长度或复杂度做稳定 tie-break

注意：
1. 排序只影响性能，不影响语义
2. 排序要基于 probe cache，不允许再额外多 prepare

五、优先使用 FlatUnionMode，收紧 CarrierSubqueryMode
参考 Calcite “尽量在更底层、更直接的物理路径做事”的思想：
1. 若 `FlatUnionMode` 可以满足语义，应优先选它
2. 只有在 aggregate/distinct/group/having 等必须时，才使用 `CarrierSubqueryMode`
3. `CarrierSubqueryMode` 下要求：
   - 全部分支都明确有索引收益，或
   - rewritten total cost 有明显优势
4. 对 join + aggregate + distinct + order by 的组合，默认更保守

六、不要试图在 H2 里硬实现 Calcite 那种执行器
明确不要做这些事情：
1. 不新增 mailbox/inbox/outbox 类执行模型
2. 不新增全局 query plan cache
3. 不实现复杂 memory tracker 体系
4. 不改成 physical operator engine

这次目标只是：
1. 减少 H2 OR rewrite 的分析期开销
2. 降低大结果集下误判 rewrite 的概率
3. 让当前方案更保守、更稳定

建议修改点
请重点检查并改造：
1. `Select.java`
2. `Query.java`（仅在必要时）
3. 测试文件 `TestOptimizations.java`

建议新增/重构的结构
1. `RewriteProbe`
2. `BranchProbe`
3. `RewriteDecisionContext`
4. `probeQuery(sql)`
5. `probeBranch(sql)`
6. `shouldAttemptExpensiveRewrite(...)`
7. `costImprovementPassesThreshold(...)`
8. `chooseRewriteMode(...)`

测试要求
请至少补这些测试：

1. 热点 prepare 开销回归
   - 不要求做微基准
   - 但至少验证同一 branch SQL 在单次 rewrite 分析中不会重复 prepare
   - 可以通过测试 hook / counter / 轻量 instrumentation 验证

2. branch ordering
   - 构造多个 branch，确保最终排序优先选择命中索引且 cost 更低的 branch

3. carrier mode 保守 gating
   - `GROUP BY + HAVING + ORDER BY + join`
   - 当 rewritten 只有轻微优势时不 rewrite

4. flat mode 仍可 rewrite
   - 高选择性 OR 查询仍然要正常 rewrite

5. expanded branches 较多但收益不足时不 rewrite

6. join + distinct + order by 大结果集倾向场景
   - 断言 rewrite 更保守

7. 保持现有正确性测试都不回退：
   - duplicate rows
   - NULL 三值逻辑
   - 参数绑定
   - trigger once
   - multiple OR groups
   - join rewrite

验证要求
1. 增量编译通过
2. 定向测试通过
3. 至少做一轮 smoke 验证：
   - 原先该 rewrite 的高选择性案例仍能 rewrite
   - 复杂大结果集倾向案例更保守
4. 如果完整测试无法跑通，要说明环境阻塞原因

最终文档
完成后新增 markdown：

`OR_TO_UNION_H2_OPTIMIZATION_PROCESS.md`

文档必须包含：
1. 为什么现有 H2 rewrite 在热点查询上有额外 prepare 成本
2. 为什么大结果集场景需要更保守
3. 本次参考了 Calcite 的哪些思路
4. 哪些 Calcite 思路没有移植，以及原因
5. 新增的 probe cache / staged gating / mode selection 设计
6. 新增测试
7. 验证结果
8. 当前仍未解决的边界

最终回复要求
1. 给出修改摘要
2. 列出关键改动文件
3. 列出新增测试
4. 列出验证结果
5. 明确说明 markdown 文档路径
```
