# OR -> UNION 的 H2 内部优化过程说明

## 1. 背景

当前这版 H2 `OR -> UNION ALL` 重写已经具备这些能力：

1. 不依赖 `_ROWID_`
2. 支持单表与 join
3. 支持聚合、`GROUP BY`、`HAVING`、`ORDER BY`、`DISTINCT`
4. 支持多个 OR group 的有限 DNF 展开

但在进一步分析 Ignite 的 H2 路径与 Calcite 路径后，可以看到两个仍然明显的问题：

1. 热点查询下，rewrite 决策阶段会重复 `prepareQuery(...)`
2. 大结果集和复杂 carrier rewrite 场景下，当前启用条件偏乐观

本次优化的目标不是把 H2 改成 Calcite，而是在当前 H2 架构下，把这些问题收紧到更可控的范围。

## 2. 参考了 Calcite 的哪些思路

这次主要借鉴的是 Calcite 的两类思路，而不是它的完整执行器设计。

### 2.1 分阶段决策

Calcite 不依赖 SQL 文本反复 prepare 来试探 rewrite，而是尽量在 plan 形成阶段做规则选择。

对应到 H2 里，本次采用的是：

1. 先做静态快速拒绝
2. 再做轻量启发式拒绝
3. 最后才进入真实 prepare + cost compare

### 2.2 对复杂大结果集场景更保守

Calcite 在 sort / aggregate / exchange / memory tracking 上有更完整的控制，所以它可以更明确地区分：

1. 哪些场景适合 aggressive 优化
2. 哪些场景应该保守

对应到 H2 里，本次没有移植执行器，只是把 carrier rewrite 的启用门槛显式提高了。

## 3. 没有移植 Calcite 的哪些部分

这次明确没有做下面这些事情：

1. 不引入全局 query plan cache
2. 不引入 mailbox / inbox / outbox 式执行模型
3. 不引入 query / node / cursor 级完整 memory tracker
4. 不把 H2 的 SQL 重写器改造成物理算子执行器

原因很直接：

1. 这会超出当前 H2 改动边界
2. 会把任务从“优化 rewrite 决策”升级成“重写执行模型”
3. 风险远高于收益

因此本次只做低侵入、可直接落地的优化。

## 4. 这次的核心改动

### 4.1 引入单次 rewrite 决策内的 probe cache

新增了 `RewriteDecisionContext`，把一次 `tryRewriteOrToUnion()` 里的 probe 行为收口到一个上下文中。

它缓存的内容包括：

1. probe SQL 对应的 prepared `Query`
2. `Query.getCost()`
3. 该 probe 是否命中非 scan 索引

这样以下几段逻辑就不再各自重复 prepare 相同 SQL：

1. branch ordering
2. partitioned branch 的索引探测
3. original query cost probe
4. rewritten query cost probe

### 4.2 加入 staged gating

本次把 rewrite 启用判断拆成了几层：

#### 第一层：静态快速拒绝

直接拒绝这些情况：

1. `ROWID`
2. view / recursive filter
3. join filter 数超过上限
4. 其它原先就不支持的语义

#### 第二层：轻量启发式拒绝

在真正构造完整 rewritten SQL 之前，先拒绝下面这类更容易退化的场景：

1. expanded branch 数较多
2. 没有 `LIMIT`
3. 同时带有 `DISTINCT` / `ORDER BY` / `GROUP BY` / `HAVING`
4. 或者本身是 join 查询

其中 carrier rewrite 比 flat rewrite 更严格。

#### 第三层：真实 cost compare

只对通过前两层的候选，再做：

1. original query prepare
2. rewritten query prepare
3. `rewrittenCost < originalCost` 比较

并且本次不再只要求“更低”，而是要求“低得足够明显”。

### 4.3 对 flat / carrier 两种模式采用不同 cost margin

这次区分了两种模式：

1. `FlatUnionMode`
2. `CarrierSubqueryMode`

两者都要求：

1. rewritten cost 严格小于 original cost

但门槛不同：

1. flat mode 允许较小 improvement
2. carrier mode 要求更明显的 improvement
3. 如果同时是复杂、大结果集倾向场景，还会进一步提高 margin

### 4.4 branch ordering 改成共享 probe 结果

`orderBranchConditions()` 现在不再单独 prepare probe SQL，而是直接复用 `RewriteDecisionContext` 中的 probe 结果。

排序规则也更清晰了：

1. 先按是否命中非 scan 索引
2. 再按 cost 升序
3. 再按 SQL 长度
4. 最后按 SQL 字典序稳定排序

### 4.5 增加测试调试统计

为了验证“单次 rewrite 分析里，相同 probe SQL 不会被重复 prepare”，这次增加了很小的一组 debug stats。

它们只服务于测试验证，包括：

1. 实际 prepare 次数
2. duplicate prepare 次数
3. probe cache hit 次数
4. 最终 branch ordering 结果

## 5. 关键文件修改点

### 5.1 `h2/src/main/org/h2/command/dml/Select.java`

这是本次最主要的修改点。

新增或重构了这些内容：

1. `RewriteDecisionContext`
2. `QueryProbe`
3. `RewriteDebugStats`
4. `RewriteMode`
5. `buildRewrittenQuery(...)`
6. `chooseRewriteMode()`
7. `shouldAttemptExpensiveRewrite(...)`
8. `costImprovementPassesThreshold(...)`

并把以下路径接入了 probe cache：

1. branch ordering
2. partitioned branch index access probe
3. original query probe
4. rewritten query probe

### 5.2 `h2/src/test/org/h2/test/db/TestOptimizations.java`

新增了这几类测试：

1. probe cache 复用
2. branch ordering
3. 单表 carrier branch count guard
4. join carrier branch count guard

原有的正确性测试没有回退，仍覆盖：

1. duplicate rows
2. `NULL` 三值逻辑
3. 参数绑定
4. trigger once
5. 多 OR group
6. join rewrite

## 6. 新增测试说明

### 6.1 probe cache 复用

验证点：

1. 同一轮 rewrite 决策内 duplicate prepare 次数为 0
2. probe cache hit 次数大于 0
3. 实际 prepare 次数显著小于“完全重复 prepare”的旧路径

### 6.2 branch ordering

验证点：

1. 三路 OR 中，更宽的 `c = 3` 分支不会被排在复合索引分支前面
2. 排序结果来自共享 probe，而不是额外 prepare

### 6.3 carrier branch count guard

验证点：

1. 对 expanded branch 数较高
2. 无 `LIMIT`
3. 同时带 `GROUP BY/HAVING/ORDER BY`

的单表 carrier 场景，不启用 rewrite。

### 6.4 join carrier branch count guard

验证点：

1. join
2. 多 OR group
3. 聚合 + having + order

组合在一起时，rewrite 更保守。

## 7. 验证结果

本次做了这些验证：

### 7.1 增量编译

通过：

1. `Select.java`
2. `TestOptimizations.java`
3. 定向 harness

### 7.2 新增优化点定向验证

使用 `h2/temp/CheckOrToUnionOptimization.java` 验证了：

1. 原本该 rewrite 的 flat 场景仍然 rewrite
2. 原本该 rewrite 的 carrier 场景仍然 rewrite
3. probe cache 复用生效
4. branch ordering 生效
5. 复杂 carrier 场景变得更保守
6. join 复杂 carrier 场景变得更保守

结果：`OK`

### 7.3 原有 rewrite 能力回归

继续运行了之前的两个定向 harness：

1. `CheckOrToUnionMultiOrExpansion`
2. `CheckOrToUnionJoinExpansion`

结果都为：`OK`

### 7.4 全量测试限制

直接运行 `org.h2.test.db.TestOptimizations` 仍然失败，但不是本次改动导致，而是当前临时 classpath 仍缺少：

1. `org.h2.test.synth.TestDiskFull`

因此本次结论以：

1. 增量编译
2. 定向 harness
3. 已有回归 harness

为主。

## 8. 当前仍未解决的边界

这次优化后，仍然还有这些边界没有解决：

1. H2 仍然没有 Calcite 那种全局 plan cache
2. H2 仍然无法感知 Ignite 分布式 reducer / network exchange 的真实代价
3. H2 仍然没有 query/node/cursor 级内存配额控制
4. 当前 margin 仍然基于 H2 本地 cost，而不是 Ignite 端到端成本

所以这次优化的定位很明确：

1. 它减少了 H2 OR rewrite 的分析期开销
2. 它让复杂大结果集场景更保守
3. 但它没有把 H2 变成 Calcite

## 9. 最终结论

本次优化完成后，当前 H2 的 OR -> UNION 路径相对之前有两个直接改进：

1. 单次 rewrite 决策中的重复 prepare 明显减少
2. 对复杂、大结果集倾向的 carrier rewrite 更保守

同时，已有的：

1. no-`_ROWID_`
2. join-aware
3. 多 OR group
4. trigger once
5. 参数同步
6. 三值逻辑正确性

都没有回退。
