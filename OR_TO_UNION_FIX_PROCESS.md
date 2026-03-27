# OR_TO_UNION 修复过程记录

## 1. 背景

这次修复针对 `OR -> UNION` 重写实现中的两个核心问题：

1. `topTableFilter` 在 rewrite 成功后的状态不正确。
2. `rewrittenQuery` 的实际类型不会是 `Select`，因此把它继续当成普通 `Select` 使用，会导致一部分分支和状态假设失效。

在排查这两个问题时，我又顺着执行链检查了一层，发现还有一个相关的运行时问题：

3. 外层 `Select` 在 `queryWithoutCache()` 中直接调用 `rewrittenQuery.query(...)`，会让 rewritten union 再次经过 `Query.query()` 的包装逻辑，可能导致触发器和缓存路径被重复套用。

## 2. 初始判断

排查入口主要在以下几个文件：

- `h2/src/main/org/h2/command/dml/Select.java`
- `h2/src/main/org/h2/command/dml/SelectUnion.java`
- `h2/src/main/org/h2/command/dml/Query.java`
- `h2/src/main/org/h2/expression/ConditionAndOr.java`
- `h2/src/test/org/h2/test/db/TestOptimizations.java`

我先确认了 rewrite 的生成方式：

- `tryRewriteOrToUnion()` 会拼接 `(...)\nUNION\n(...)`
- `prepareRewriteQuery()` 通过 `session.prepare(sql)` 重新解析这个 SQL

这意味着 rewrite 成功后的对象，在语义上是 union query，对应的实现应当是 `SelectUnion`，而不是普通 `Select`。

因此，后续修复的原则很明确：

- 不把 rewritten union 伪装成“还有单一 `topTableFilter` 的普通 `Select`”
- 外层原始 `Select` 只保留 wrapper 职责
- 真正的 union 执行交给 rewritten query
- 但不能让 rewritten query 再走一遍本不该重复的外层包装逻辑

## 3. 修改思路

### 3.1 收紧 `rewrittenQuery` 的类型

原实现把它定义成 `Query`，这会让后续代码容易产生错误假设。

这次改成：

```java
private SelectUnion rewrittenQuery;
```

同时把 rewrite 结果准备逻辑拆成：

- `prepareQuery(String sql)`：通用 prepare
- `prepareRewriteUnion(String sql)`：只接受 `SelectUnion`

这样可以把“这个 rewrite 结果必须是 union”这件事显式化。

### 3.2 rewrite 成功后显式清空 `topTableFilter`

原始问题之一是：rewrite 成功后，当前 `Select` 仍保留此前 plan 阶段求出来的 `topTableFilter`。

这个状态会误导后续代码，让它以为当前对象还是一个普通单查询 `Select`。

这里最初考虑过在 rewrite 成功后直接清空：

```java
topTableFilter = null;
```

但这样会把“当前 wrapper 没有单一 runtime top filter”变成外部调用方可能遇到的 `null`，不够稳妥。

最终采用的方式是：

- 保留原始 simple select 规划阶段求出来的 `topTableFilter`
- 把它视为原始查询的计划元数据
- 不再把它当成 rewrite 后真实执行路径的入口

同时配套收紧以下方法的行为：

- `prepareJoinBatch()`
- `getJoinBatch()`
- `getTopTableFilter()`

处理原则是：

- `getTopTableFilter()` 仍可返回原始查询的 filter 元数据，避免外层读到 `null`
- 但不再把当前对象当作还能参与普通 join batch 的 simple select

### 3.3 修正执行路径，避免重复经过 `Query.query()`

这是这次修复里最关键的补充点。

原实现里，外层 `Select.queryWithoutCache()` 在 rewrite 场景下会直接执行：

```java
rewrittenQuery.query(maxRows, target)
```

问题在于：

- 外层 `Select.query(...)` 本身已经走过了一层 `Query.query()`
- 这里再调用一次 `rewrittenQuery.query(...)`，会让 rewritten union 及其分支再次走 `Query.query()`

这种双层包装会带来两个风险：

1. `BEFORE SELECT` trigger 可能被重复触发
2. 查询缓存判断会在不该发生的层次再次发生

为了解决这个问题，我采用了“direct path”方案：

#### 在 `Query` 中新增一个内部直达入口

新增：

```java
final ResultInterface queryWithoutCacheDirect(int limit, ResultTarget target)
```

这个方法只保留 lazy 开关处理，但绕过 `Query.query()` 的 trigger / cache 包装。

#### 在 rewrite 执行期间设置线程本地标记

在 `Select` 中新增：

- `OR_TO_UNION_EXECUTION`

作用：

- 标记当前正在执行的是“由外层 rewritten select 代理进入的 union 执行”
- union 分支据此决定是否直接调用子查询的 `queryWithoutCacheDirect()`

#### `SelectUnion` 在 branch 层按上下文选择调用方式

新增 `queryBranch(Query query)`：

- 普通路径：`query.query(0)`
- rewrite 执行路径：`query.queryWithoutCacheDirect(0, null)`

这样可以保证：

- 外层只有一层包装逻辑
- union 内部分支仍能正常执行
- 不会重复触发 trigger / cache 包装

## 4. 实际修改点

### 4.1 `h2/src/main/org/h2/command/dml/Query.java`

新增：

- `queryWithoutCacheDirect(int limit, ResultTarget target)`

用途：

- 给 rewrite 后的委托执行提供一个绕过 `Query.query()` 包装的入口

### 4.2 `h2/src/main/org/h2/command/dml/Select.java`

主要修改：

- 新增 `OR_TO_UNION_EXECUTION`
- 将 `rewrittenQuery` 从 `Query` 改为 `SelectUnion`
- rewrite 成功后保留原始 `topTableFilter`，但不再把它视为 rewrite 后的运行时入口
- `queryWithoutCache()` 改为走 direct path，而不是再次调用 `rewrittenQuery.query(...)`
- `prepareJoinBatch()` 在 rewrite 场景下直接返回
- `getJoinBatch()` 在 rewrite 场景下返回 `null`
- `getTopTableFilter()` 继续返回原始查询的 `topTableFilter`
- 新增 `prepareQuery()` / `prepareRewriteUnion()`
- 新增 `isOrToUnionExecution()`

### 4.3 `h2/src/main/org/h2/command/dml/SelectUnion.java`

主要修改：

- 新增 `queryBranch(Query query)`
- 将原来的 `left.query(0)` / `right.query(0)` 替换为 `queryBranch(...)`
- lazy union 路径里同样改为通过 `queryBranch(...)` 调度

### 4.4 `h2/src/test/org/h2/test/db/TestOptimizations.java`

新增回归测试：

- `testConvertOrToUnionTriggerOnce()`

这个测试专门验证：

- `EXPLAIN PLAN` 里仍然出现 `UNION`
- 结果行数正确
- `BEFORE SELECT` trigger 在 rewrite 场景下只触发一次

## 5. 为什么这样改

这次修复的核心不是“把几个空指针分支补上”，而是重新明确 rewritten 后当前对象的语义边界。

rewrite 前：

- 当前对象是一个普通 `Select`
- 它有自己的 `topTableFilter`
- 它可以参与普通 join batch 准备

rewrite 后：

- 当前对象更像一个 wrapper
- 真正执行的是一个 `SelectUnion`
- wrapper 不应该继续暴露 simple select 的内部状态

如果还继续保留原来的 `topTableFilter`、`JoinBatch` 语义，代码表面上能跑，但状态模型是错的，后面很容易继续长出无效分支和边界 bug。

所以这次修复采用的是“把状态边界收紧”，而不是“继续兼容错误状态”。

## 6. 验证方式

### 6.1 自动化验证

我补充了一个针对性的测试：

- `testConvertOrToUnionTriggerOnce()`

它覆盖了这次修复最关键的行为回归点。

### 6.2 本地 smoke test

由于当前仓库的完整构建存在环境性问题，我额外做了一次最小化 smoke test，验证以下结果：

1. `EXPLAIN PLAN FOR SELECT * FROM test WHERE a = 1 OR b = 2`
   输出中出现 `UNION`
2. 第一个分支命中 `IDX_TEST_A`
3. 第二个分支命中 `IDX_TEST_B`
4. `SELECT COUNT(*) FROM test WHERE a = 1 OR b = 2` 返回 `3`
5. 子查询 join 场景返回 `5`
6. `BEFORE SELECT` trigger 触发次数为 `1`

smoke test 结果通过。

## 7. 未完成项和环境说明

本次没有跑完整 Maven / 全量测试，原因不是这次修改本身，而是仓库当前已有的构建问题：

1. `mvnw` 会被现有 `tools.jar` 的 POM 配置拦住
2. `build.bat compile` 在当前 JDK 11 环境下会卡在一个与本次修复无关的旧测试编译错误上

因此本次确认方式是：

- 代码静态检查
- 定向回归测试补充
- 最小化运行时 smoke test

## 8. 结论

这次修复最终解决了三类问题：

1. rewrite 成功后 `topTableFilter` 状态错误的问题
2. `rewrittenQuery` 实际是 union，却被当成普通 `Select` 使用的问题
3. rewrite 执行路径中 trigger / cache 包装可能重复进入的问题

整体思路可以概括为一句话：

> 不再把 rewritten union 伪装成普通 `Select`，而是把 wrapper 和真实执行对象的职责边界分开。
