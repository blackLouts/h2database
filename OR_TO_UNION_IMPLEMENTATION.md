# H2 `OR -> UNION` 优化实现说明

## 一、任务目标

本次任务的目标，是围绕 `ConditionAndOr.optimize()` 中这条注释所表达的方向，做一个可运行的第一版实现：

```java
// TODO optimization: convert .. OR .. to UNION if the cost is lower
```

也就是：

- 当 `WHERE` 条件中存在 `OR`
- 且改写成 `UNION` 后预估成本更低
- 则让 H2 优先执行改写后的 `UNION` 查询

但这次实现没有追求“全场景支持”，而是刻意做成了一个**保守、可控、默认关闭**的第一版。

本版特征：

- 默认关闭
- 仅支持简单单表 `SELECT`
- 仅支持顶层 `OR`
- 仅在预估成本明显更低时才触发

## 二、本次修改的类

### 1. `h2/src/main/org/h2/engine/DbSettings.java`

新增配置项：

- `OPTIMIZE_OR_TO_UNION`

默认值：

- `false`

作用：

- 将这次的新优化做成显式开关
- 避免直接改变现有查询规划行为

这样只有在连接串或数据库设置中显式开启时，才会触发该优化。

## 2. `h2/src/main/org/h2/expression/ConditionAndOr.java`

新增方法：

- `getAndOrType()`

作用：

- 供查询层逻辑识别当前条件节点到底是 `AND` 还是 `OR`
- 避免把 `UNION` 改写逻辑硬塞到表达式层

这里没有直接实现 `OR -> UNION`，只是补了一个必要的访问接口。

## 3. `h2/src/main/org/h2/command/dml/Select.java`

这是本次实现的核心文件。

新增内容包括：

- `rewrittenQuery`
- `OR_TO_UNION_REWRITE_DISABLED`
- `tryRewriteOrToUnion()`
- `prepareRewriteQuery(String sql)`
- `prepareRewriteCandidate(String sql)`
- `buildSimpleSelectSQL(TableFilter filter, Expression where)`
- `flattenOrBranches(Expression expression, ArrayList<Expression> branches)`
- `synchronizeRewrittenParameters()`

同时修改了这些方法的行为：

- `prepare()`
- `queryMeta()`
- `queryWithoutCache()`
- `prepareJoinBatch()`
- `getJoinBatch()`
- `getCost()`
- `getPlanSQL()`
- `getTopTableFilter()`

作用：

- 在 `Select.prepare()` 阶段尝试进行 `OR -> UNION` 重写
- 对原始查询和改写候选分别做成本估算
- 如果候选更优，则把运行时执行和 `EXPLAIN` 输出都委托给改写后的 `Query`

## 4. `h2/src/test/org/h2/test/db/TestOptimizations.java`

新增测试：

- `testConvertOrToUnion()`

作用：

- 验证 `EXPLAIN PLAN` 中确实出现 `UNION`
- 验证两个分支分别命中各自索引
- 验证结果行数正确，且重复行被去重

## 三、为什么不直接在 `ConditionAndOr.optimize()` 里实现？

这是这次设计中最关键的判断。

原因很简单：

- `ConditionAndOr.optimize()` 返回的是 `Expression`
- 但 H2 里的 `UNION` 是 `Query` 级结构，由 `SelectUnion` 表示

也就是说：

- `OR` 条件属于表达式层
- `UNION` 属于查询层

所以这条 TODO 虽然写在 `ConditionAndOr.optimize()` 附近，但真正可落地的实现位置，不应该是表达式层，而应该是查询层。

这也是为什么本次实现最终放在了 `Select.prepare()` 中。

`Select.prepare()` 的优势在于它已经具备以下上下文：

- 当前查询的 `condition`
- 当前查询涉及的 `filters`
- 优化器使用的成本信息
- 最终执行计划建立过程

## 四、本次实现的整体流程

### 第 1 步：判断是否满足改写前提

在 `tryRewriteOrToUnion()` 中，首先做了严格的资格判断。

当前只允许以下场景进入改写逻辑：

- 已开启 `OPTIMIZE_OR_TO_UNION`
- 当前是普通 `Select`
- 只有一个表
- 没有 join
- 没有 nested join
- 没有 `DISTINCT`
- 没有 `GROUP BY`
- 没有 `HAVING`
- 没有 `ORDER BY`
- 没有 `LIMIT`
- 没有 `OFFSET`
- 没有 `SAMPLE_SIZE`
- 没有 `FOR UPDATE`
- `WHERE` 条件顶层必须是 `OR`

这样做的目的是先把语义风险控制住，不让第一版实现一下子扩散到复杂查询。

### 第 2 步：把顶层 `OR` 展开为多个分支

使用 `flattenOrBranches()` 对顶层 `OR` 做递归展开。

例如：

```sql
WHERE a = 1 OR b = 2 OR c = 3
```

会被展开为 3 个 branch。

这里的 branch 保留原有表达式结构，不做额外的布尔代数重写。

### 第 3 步：为每个分支构造一个简单 `SELECT`

每个分支会生成一个独立 SQL：

```sql
SELECT ...
FROM table
WHERE <当前分支条件>
```

这里本次实现采用的是**SQL round-trip** 方案，也就是：

1. 从当前 `Select` 生成 branch SQL
2. 再通过 `session.prepare(sql)` 把这个 SQL 重新解析成独立的 `Query`

之所以这么做，是因为当前代码库里并没有通用的 `Select` 深拷贝能力。

如果直接做 AST clone，会马上遇到这些问题：

- `Select` 复制
- `TableFilter` 复制
- 参数对象复制与映射
- 表达式树复制
- 查询状态隔离

第一版如果强上这条路，风险会明显更高。

### 第 4 步：分别估算原始查询和候选查询成本

当前做法是分别 prepare：

- 原始 SQL
- 每个 branch SQL

然后用它们自己的 `Query.getCost()` 作为估算值。

成本模型目前是保守版本：

- `originalCost = 原始查询成本`
- `unionCost = 各 branch 成本之和 + 一个小的固定惩罚`

当前阈值：

- 只有当 `unionCost < originalCost * 0.9` 时才触发重写

也就是说，只有明显更优才会启用，避免边际收益就改写。

### 第 5 步：生成最终的 `UNION` 查询

如果候选更优，则将 branch SQL 组装成：

```sql
(branch1)
UNION
(branch2)
...
```

这里刻意使用的是 `UNION`，不是 `UNION ALL`。

原因：

- 原始 `OR` 语义下，同一行即使同时满足多个分支，也只能返回一次
- 用 `UNION` 才能保持这一语义

例如：

```sql
WHERE a = 1 OR b = 2
```

如果某一行同时满足 `a = 1` 和 `b = 2`，原始查询只返回一行，因此这里必须做去重。

### 第 6 步：运行时委托给改写后的查询

如果重写成功，当前 `Select` 会保存一个 `rewrittenQuery`。

之后这些方法都委托给它：

- `queryMeta()`
- `queryWithoutCache()`
- `prepareJoinBatch()`
- `getCost()`
- `getPlanSQL()`
- `getTopTableFilter()`

这样最终执行的就是改写后的 `UNION` 查询，而不是原来的单条 `OR` 查询。

## 五、实现过程中遇到的关键问题

### 1. 递归重写导致栈溢出

这是本次实现中真实出现过的一个问题。

问题过程如下：

1. 当前查询进入 `tryRewriteOrToUnion()`
2. 为了估算 branch 成本，调用 `session.prepare(branchSql)`
3. 新生成的 `Select` 在 `prepare()` 中又继续尝试 `OR -> UNION`
4. 候选查询再次生成候选查询
5. 最终进入无限递归，触发 `StackOverflowError`

这是运行 smoke test 时实际打出来的问题，不是理论推测。

解决方案：

- 新增线程本地变量 `OR_TO_UNION_REWRITE_DISABLED`
- 在候选 SQL 的 `prepare` 期间临时关闭本优化
- prepare 结束后再恢复

这样做的效果是：

- 原始查询可以尝试 `OR -> UNION`
- 候选查询本身不会再次参与这次优化

从而避免递归重写。

## 六、验证过程

### 1. 编译验证

由于当前仓库 Maven 构建在本机环境下受旧 `tools.jar` 配置影响，不能直接顺利跑完整 Maven 测试，所以先做了局部编译验证。

使用 `javac` 编译检查了这些主类：

- `DbSettings.java`
- `ConditionAndOr.java`
- `Select.java`
- `Shell.java`
- `Driver.java`

编译结果通过。

### 2. 运行时 smoke test

随后用编译出来的类做了一个内存库 smoke test，执行 SQL 如下：

```sql
drop table if exists test;
create table test(a int, b int, payload varchar(10));
create index idx_test_a on test(a);
create index idx_test_b on test(b);
insert into test values
    (1, 0, 'a'),
    (0, 2, 'b'),
    (1, 2, 'c'),
    (9, 9, 'd');

explain plan for select * from test where a = 1 or b = 2;
select count(*) from test where a = 1 or b = 2;
```

实际观察到：

- `EXPLAIN PLAN` 输出中已经变成了两段 `UNION`
- 第一段使用 `IDX_TEST_A`
- 第二段使用 `IDX_TEST_B`
- `COUNT(*)` 返回 `3`

说明：

- 改写确实生效了
- 每个 branch 都使用了各自索引
- 同时满足两个 branch 的行没有重复返回

## 七、新增测试说明

新增测试方法：

- `TestOptimizations.testConvertOrToUnion()`

测试内容：

1. 使用 `OPTIMIZE_OR_TO_UNION=TRUE` 打开开关
2. 建表并分别为 `a`、`b` 建索引
3. 执行：

```sql
SELECT * FROM test WHERE a = 1 OR b = 2
```

4. 验证：

- `EXPLAIN PLAN` 中包含 `UNION`
- `EXPLAIN PLAN` 中包含 `IDX_TEST_A`
- `EXPLAIN PLAN` 中包含 `IDX_TEST_B`
- 返回行数为 3

## 八、当前实现的限制

这次实现是一个很保守的第一版。

### 当前支持

- 简单单表 `SELECT`
- 顶层 `OR`
- 只读查询

### 当前不支持

- join
- nested join
- `DISTINCT`
- 聚合查询
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- `LIMIT`
- `OFFSET`
- `FOR UPDATE`
- 更复杂的布尔归约
- 通用 AST clone

## 九、当前风险与技术债

### 1. 目前使用的是 SQL round-trip 方案

优点：

- 实现快
- 候选查询彼此隔离
- 不需要引入复杂 AST clone

缺点：

- 不够优雅
- 一旦后续支持更多复杂场景，维护成本会上升
- 参数、别名、复杂表达式等边界场景需要继续观察

### 2. 成本模型目前比较简单

现在的 `unionCost` 计算只是：

- 各 branch 成本求和
- 再加一个较小的固定惩罚

这足以支持第一版保守实现，但还远不能算成熟的优化器模型。

### 3. 还没有跑完整仓库测试

受当前本地构建环境影响，这次没有完成整套 test suite。

目前实际完成的是：

- 局部编译通过
- 运行时 smoke test 通过
- 新增了定向测试源码

因此，这一版更适合作为“可审阅、可继续推进的实验性实现”，而不是立即当成最终完成版。

## 十、后续建议

建议下一步按下面顺序推进：

1. 在兼容该仓库构建方式的环境中跑完整测试。
2. 增加负向测试，验证不该改写的查询确实不会被改写。
3. 增加参数化 SQL 的专项测试。
4. 如果后续要扩大适用范围，优先考虑补一个窄范围的 `Select` clone helper，而不是继续扩展 SQL round-trip。
5. 后续根据更多数据集表现，重新调整成本阈值和 duplicate penalty。

## 十一、总结

本次任务已经落成一个可运行的 `OR -> UNION` 优化第一版：

- 实现位置在查询层，而不是表达式层
- 有独立配置开关，默认关闭
- 只在简单单表场景启用
- 通过 `UNION` 保证重复行语义正确
- 已完成编译验证和运行时 smoke test

这版实现适合作为代码评审和后续扩展的起点，但还不适合直接放宽为全场景通用优化。
