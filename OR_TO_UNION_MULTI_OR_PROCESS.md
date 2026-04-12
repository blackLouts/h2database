# OR -> UNION 多 OR 扩展过程说明

## 1. 背景

当前仓库里的 OR -> UNION 改写已经具备这些能力：

- 不依赖 `_ROWID_`
- 支持单表
- 支持 `INNER JOIN / LEFT JOIN / RIGHT JOIN`
- 支持 `COUNT(*) / COUNT(1)`
- 支持 `GROUP BY / HAVING / ORDER BY / DISTINCT`
- 支持 branch 内部包含 `AND`

但它还有一个明显边界：

- 只能稳定处理“一个 OR 组”

例如这些可以处理：

- `a = 1 OR b = 1 OR c = 1`
- `joinPredicate AND (A OR B)`
- `(A AND B) OR C`

但这些不行：

- `(A OR B) AND (C OR D)`
- `joinPredicate AND (A OR B) AND (C OR D)`
- `A OR (B AND (C OR D))`

## 2. 原问题在哪里

问题点在 [Select.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/Select.java) 里的旧分析逻辑。

旧逻辑的核心思路是：

1. 先把顶层 `AND` 拆平
2. 在这些 conjunct 里找一个 `OR`
3. 把剩余 conjunct 当作 invariant 条件
4. 只对这个唯一的 `OR` 做 branch 展开

这会导致：

- 一旦顶层 `AND` 里出现第二个 `OR` conjunct，就直接放弃 rewrite
- 如果某个 branch 内部还嵌套了新的 `OR`，也不会继续展开

所以当前版本“多个 OR 无法转化成 UNION”的根因不是 SQL builder，而是布尔分析模型太窄。

## 3. 这次的扩展思路

这次没有引入新的私有列，也没有回退现有 no-`_ROWID_` 方案，而是把布尔分析从“单 OR 组”升级成“有限 DNF 展开”。

新的思路是：

1. 递归遍历 `AND / OR`
2. 把条件树在受控范围内展开成若干个“完整 branch”
3. 每个 branch 都是一个纯 `AND` 条件集合
4. 再对这些完整 branch 继续使用现有的：
   - `UNION ALL`
   - `NOT COALESCE(previousOr, FALSE)` 互斥分流

这样可以统一覆盖：

- `A OR B OR C`
- `(A OR B) AND (C OR D)`
- `A OR (B AND (C OR D))`
- join 条件被优化器折进 `WHERE` 后的复杂布尔形态

## 4. 为什么选“有限 DNF 展开”

原因很直接：

- 它能自然表达多个 OR 组
- 它和现有 `UNION ALL + 互斥 branch` 路径能直接对接
- 不需要 `_ROWID_`
- 不需要引入 H2 私有伪列
- 对 Ignite 这类下游复用方更友好

但不能做成“通用布尔化简器”，否则会很快遇到 branch explosion。

所以这次的原则是：

- 只处理 `ConditionAndOr` 里的 `AND / OR`
- 不对任意 `NOT` 做德摩根展开
- 只做有限、可控的 DNF 展开

## 5. branch explosion 控制

为了避免 `(A1 OR A2 ...) AND (B1 OR B2 ...) ...` 这类表达式爆炸，这次新增了两层上限：

- `OR_TO_UNION_MAX_OR_GROUPS = 4`
- `OR_TO_UNION_MAX_EXPANDED_BRANCHES = 16`

控制方式：

1. 递归展开时统计 OR group 数
2. AND 笛卡尔积前先判断理论 branch 数是否超过上限
3. 展开后再做一次 branch 去重
4. 如果最终 expanded branches 超过上限，直接放弃 rewrite

这让优化器保持“有限展开”，不会变成一个难以收敛的逻辑重写器。

## 6. 三值逻辑保证

互斥分流仍然保留原来的关键语义：

- `branch1`
- `branch2 AND NOT COALESCE(branch1, FALSE)`
- `branch3 AND NOT COALESCE(branch1 OR branch2, FALSE)`

这里必须继续使用：

`NOT COALESCE(previousOr, FALSE)`

而不是：

`NOT(previousOr)`

原因是 SQL 有三值逻辑。当前面 branch 的组合结果是 `NULL` 时，应该把它当成“之前没有明确命中 TRUE”，否则后续 branch 会被错误过滤掉。

这次新增的多 OR-group 测试里，专门保留了 `NULL` 数据来验证这一点。

## 7. 代码改动摘要

### [Select.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/Select.java)

主要变化：

- 把旧的单 OR 分析替换为 `analyzeBooleanRewriteCondition()`
- 新增递归展开逻辑：
  - `expandConditionBranches(...)`
  - `mergeOrBranchSets(...)`
  - `combineAndBranchSets(...)`
- 新增 branch 规范化与去重：
  - `buildBranchKey(...)`
  - `buildExpandedBranchConditions(...)`
- 新增 branch 成本排序：
  - `orderBranchConditions(...)`
- 保留并继续复用现有：
  - carrier rewrite
  - aggregate rewrite
  - direct execution path
  - parameter synchronize
  - cost gating

其中一个重要变化是：

- 现在不是先找“唯一一个 OR”
- 而是直接把整个 `condition` 在 cap 范围内展开成完整 branch 集合

### [TestOptimizations.java](D:/workspace/h2database/h2/src/test/org/h2/test/db/TestOptimizations.java)

新增了多 OR-group 回归测试，包括：

- 三分支单 OR：`a = 1 OR b = 1 OR c = 3`
- 多 OR-group：`(a = 1 OR b = 1) AND (c = 3 OR d = 4)`
- 多 OR-group 参数绑定
- 多 OR-group 重复物理行
- 多 OR-group `NULL` 语义
- 嵌套残余 OR：`a = 1 OR (b = 1 AND (c = 3 OR d = 4))`
- branch explosion guard
- 多 OR-group lower-cost gate
- 多 OR-group trigger once
- join 多 OR-group
- join 多 OR-group + count
- join 多 OR-group + group/having/order
- join 多 OR-group 参数绑定

## 8. 典型语义示例

### 已支持的三路 OR

`SELECT * FROM test WHERE a = 1 OR b = 1 OR c = 1`

这类语句本质上还是“一个 OR 组”，会展开成 3 个 branch。

### 这次新增支持的多个 OR 组

`SELECT * FROM test WHERE (a = 1 OR b = 1) AND (c = 3 OR d = 4)`

会在 cap 范围内展开成完整 branch，例如：

- `a = 1 AND c = 3`
- `a = 1 AND d = 4`
- `b = 1 AND c = 3`
- `b = 1 AND d = 4`

再对这些 branch 做互斥化并用 `UNION ALL` 拼接。

### 这次顺带打通的嵌套 OR

`SELECT * FROM test WHERE a = 1 OR (b = 1 AND (c = 3 OR d = 4))`

现在也能在有限展开范围内转换为 UNION。

## 9. 成本门槛

这次没有放松原有 cost gating，仍然要求：

1. 原始 executable SQL prepare 成功
2. rewritten executable SQL prepare 成功
3. 至少一个 branch 实际走非 scan 索引
4. `rewrittenCost < originalCost`

只要任一条件不满足，就放弃 rewrite。

另外，多 OR-group 的展开即使语义上可行，也会受 branch cap 约束；超 cap 会直接跳过。

## 10. 验证结果

本次做了这些验证：

### 编译验证

通过增量编译：

- [Select.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/Select.java)
- [Query.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/Query.java)
- [SelectUnion.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/SelectUnion.java)
- [Aggregate.java](D:/workspace/h2database/h2/src/main/org/h2/expression/Aggregate.java)
- [TestOptimizations.java](D:/workspace/h2database/h2/src/test/org/h2/test/db/TestOptimizations.java)

### 定向 smoke

新增并运行了一个临时 smoke harness：

- [CheckOrToUnionMultiOrExpansion.java](D:/workspace/h2database/h2/temp/CheckOrToUnionMultiOrExpansion.java)

验证通过的内容包括：

- 三路 OR
- 多 OR-group
- 参数
- `NULL`
- 嵌套 OR
- branch explosion guard
- trigger once
- join 多 OR-group
- join 多 OR-group 聚合

结果：`OK`

同时回跑了原来的 join smoke：

- [CheckOrToUnionJoinExpansion.java](D:/workspace/h2database/h2/temp/CheckOrToUnionJoinExpansion.java)

结果：`OK`

### 完整测试入口

直接运行 `org.h2.test.db.TestOptimizations` 仍然会被当前临时 classpath 缺少 `org.h2.test.synth.TestDiskFull` 挡住。这是本地测试运行环境问题，不是这次改动引入的问题。

## 11. Ignite 相关考虑

这次扩展继续遵守了之前的兼容约束：

- 不使用 `_ROWID_`
- 不使用 H2 私有伪列
- 参数顺序不乱
- SQL 结构仍是标准 `UNION ALL + derived table`

因此它比 `_ROWID_` 方案更有机会被 Ignite 一类下游系统复用。

需要继续注意的是：

- 聚合 carrier rewrite 仍然会引入 derived table
- 如果未来要真正把这套 rewrite 挂进 Ignite indexing 流程，还需要验证参数映射、subquery 标记和 splitter/traverser 侧行为

## 12. 当前仍未支持的边界

这次仍然没有放开的边界包括：

- 无限制布尔归一化
- 任意 `NOT` 展开
- `FULL OUTER JOIN`
- view / recursive table
- `FOR UPDATE`
- `SAMPLE_SIZE`
- 超过 branch cap 的复杂 OR 组合
- 更广泛的聚合家族，目前仍以现有 count 路径为主

## 13. 结论

这次修复的本质不是“把多个 OR 特判补进去”，而是把原来的单 OR 分析升级成了有限 DNF 展开模型。

这样做之后：

- `A OR B OR C` 继续能转
- `(A OR B) AND (C OR D)` 开始能转
- `A OR (B AND (C OR D))` 这类有限嵌套也能转
- 同时仍然保住了：
  - no-`_ROWID_`
  - join-aware
  - aggregate-aware
  - strict cost gating
  - trigger once

也就是说，这次扩展把 OR -> UNION 从“单 OR 组优化”推进成了“有限复杂布尔条件优化”，但仍然保持在可控范围内。
