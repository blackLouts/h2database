# H2 与 Calcite 在 Ignite 中的性能对比结论

## 背景

本次对比的目标不是单纯比较两个 SQL 优化器谁“更聪明”，而是分析它们在 Ignite 中面对两类典型压力场景时，为什么表现差异明显：

1. 热点查询
2. 大结果集查询

这里重点对比的是：

- H2 路径：`modules/indexing`
- Calcite 路径：`modules/calcite`

## 结论摘要

Calcite 对这两类问题的改善是比较明显的，根本原因不是单点优化，而是三层能力一起发生了变化：

1. 计划复用方式变了
2. 执行模型变了
3. 中间结果和内存控制方式变了

对应到现象上：

- 热点查询：Calcite 更容易把成本压到“首次规划”上，后续直接复用 plan
- 大结果集：Calcite 更容易把风险控制在“有界缓冲、背压、内存配额”范围内

## 一、热点查询为什么 Calcite 改善明显

### 1. H2 主要依赖每连接的 statement cache

H2 路径里的缓存核心是每个 H2 连接自己的 `PreparedStatement` 缓存。

关键代码：

- `modules/indexing/.../H2Connection.java`
- `modules/indexing/.../H2StatementCache.java`

特点：

1. 缓存是每连接隔离的，不是全局 plan cache
2. 同一 SQL 换一个连接，通常还是要重新 prepare
3. schema 变化、statement 失效、cache 抖动都会导致重新解析/优化

这意味着热点查询是否能快，很大程度上取决于：

1. 是否命中同一个 H2 连接
2. 该连接上的 statement cache 是否仍然保留这条 SQL

### 2. Calcite 有全局 QueryPlanCache

Calcite 路径在 `CalciteQueryProcessor` 中会先查 `QueryPlanCache`，命中后直接复用 plan copy。

关键代码：

- `modules/calcite/.../CalciteQueryProcessor.java`
- `modules/calcite/.../prepare/QueryPlanCacheImpl.java`
- `modules/calcite/.../prepare/CacheKey.java`

特点：

1. cache 是引擎级的，不是单连接级的
2. cache key 包含：
   - schema
   - SQL 文本
   - 上下文 key
   - 参数类型
3. 不依赖参数值，因此一类热点参数查询更容易共享同一个 plan
4. schema/index 变化时统一失效，行为更可控

### 3. 这对热点查询的直接影响

这意味着 Calcite 在热点查询上的优势主要来自：

1. 计划复用粒度更高
2. 不需要像 H2 那样频繁重新走 JDBC prepare/ResultSet 入口
3. 如果做 OR 优化、join 重排、聚合拆分等，也是在 Rel/physical plan 层完成，而不是把 SQL 文本拼来拼去再反复 prepare

因此在高频、参数不同但类型稳定的热点查询下，Calcite 通常比 H2 更稳定。

## 二、大结果集为什么 Calcite 改善明显

### 1. H2 两段式执行更依赖 ResultSet 和 reducer merge

H2 路径中，本地和分布式 SQL 结果都大量围绕下面这些对象展开：

- `PreparedStatement`
- `ResultSet`
- `ResultInterface`
- two-step reducer

关键代码：

- `modules/indexing/.../IgniteH2Indexing.java`
- `modules/indexing/.../H2ResultSetIterator.java`
- `modules/indexing/.../twostep/MapQueryResult.java`
- `modules/indexing/.../twostep/AbstractReducer.java`

特征：

1. map 端按页从 `ResultSet`/`ResultInterface` 取数据
2. reduce 端把取回的页放进 merge 结构
3. merge 结构受 `IGNITE_SQL_MERGE_TABLE_MAX_SIZE` 控制
4. 结果过大时会直接触发 “Fetched result set was too large”

换句话说，H2 路径对大结果集的控制更像是：

1. 先产生结果
2. 再分页搬运
3. reducer 端尽量兜底

### 2. Calcite 是算子化执行，不是 ResultSet 驱动

Calcite 路径走的是执行节点树：

- `RootNode`
- `SortNode`
- `HashAggregateNode`
- `Inbox`
- `Outbox`
- `TableSpoolNode`
- `IndexSpoolNode`

关键代码：

- `modules/calcite/.../exec/ExecutionServiceImpl.java`
- `modules/calcite/.../exec/LogicalRelImplementor.java`
- `modules/calcite/.../exec/rel/RootNode.java`
- `modules/calcite/.../exec/rel/Outbox.java`
- `modules/calcite/.../exec/rel/Inbox.java`
- `modules/calcite/.../exec/rel/SortNode.java`
- `modules/calcite/.../exec/rel/HashAggregateNode.java`

这意味着它不是把一个大查询先交给 H2 生成 `ResultSet`，而是：

1. 先得到物理计划
2. 再用执行节点按需推/拉数据
3. 节点之间通过有界 buffer 和 batch 交互

### 3. Calcite 有显式背压

Calcite 的 `Outbox/Inbox` 之间有 batch 与 acknowledge 机制。

关键点：

1. `Outbox` 只有在下游 buffer ready 时才继续发
2. `IO_BATCH_SIZE`、`IO_BATCH_CNT` 控制飞行中的数据量
3. `RootNode` 也是按 `IN_BUFFER_SIZE` 拉取

这使得大结果集不会像 H2 两段式 reducer 那样更偏向“先取回来再处理”，而是更接近流式、有界、可回压的模型。

### 4. Calcite 有更完整的内存记账

Calcite 引入了：

- global memory tracker
- per-query memory tracker
- per-node row tracker
- cursor 级 tracker

关键代码：

- `modules/calcite/.../exec/tracker/GlobalMemoryTracker.java`
- `modules/calcite/.../exec/tracker/QueryMemoryTracker.java`
- `modules/calcite/.../exec/rel/MemoryTrackingNode.java`
- `modules/calcite/.../util/ListFieldsQueryCursor.java`

这带来的直接收益是：

1. 排序、哈希聚合、spool 等中间态可以显式记账
2. 超过 quota 时可以 fail-fast
3. `getAll()` 这种场景也能继续落在 tracker 体系里

而 H2 路径更多是“结果已经产生了，再去分页读取和传输”，对中间态的控制明显更弱。

## 三、Calcite 为什么对复杂查询更友好

Calcite 在 physical plan 层就显式区分了：

1. `MapHashAggregate`
2. `ReduceHashAggregate`
3. `Sort`
4. `Spool`
5. `Exchange`

关键代码：

- `modules/calcite/.../exec/LogicalRelImplementor.java`

这意味着：

1. 聚合可以 map 端先收敛一轮
2. 排序和 spool 是执行器原生概念，不是外部 SQL 包装副作用
3. 网络交换是显式节点，不是 `ResultSet` 外挂逻辑

对 join、聚合、排序、大结果集来说，这类结构化执行通常比 H2 的 SQL 文本 + ResultSet 路径更可控。

## 四、对当前 H2 OR -> UNION 实现的启示

当前 H2 里的 OR -> UNION 优化，即使语义已经修到比较完整，仍然有两个天然短板：

### 1. 它主要是 SQL 重写，不是物理计划规则

这会导致：

1. 是否启用 rewrite 需要额外 prepare/probe
2. 热点查询的编译期开销更容易放大
3. 很难感知 Ignite 分布式执行的真实代价

### 2. H2 的 cost 只看本地 plan，不看 Ignite 全链路

当前 H2 `rewrittenCost < originalCost` 只能说明：

1. 本地 H2 optimizer 认为 rewrite 更便宜

但它看不到：

1. 网络页传输
2. reducer 压力
3. 大结果集下的 merge table 行为
4. Ignite 侧 cursor/getAll 的真实负担

所以这套 rewrite 在 H2 本地可能成立，在 Ignite 分布式链路里不一定总是成立。

## 五、最终判断

Calcite 在 Ignite 中对热点查询和大结果集问题的改善，核心原因可以归纳为：

1. 全局 plan cache 替代了 H2 的单连接 statement cache 主导模式
2. 算子化执行替代了 ResultSet 驱动的主路径
3. exchange/inbox/outbox 提供了有界缓冲和背压
4. sort/hash aggregate/spool 等中间态有显式内存跟踪
5. map/reduce 物理计划是引擎原生能力，不是 SQL 文本层面的拼装结果

## 六、边界说明

这不代表 Calcite 没有性能问题，而是它把风险变成了：

1. 更可观测
2. 更可限额
3. 更容易通过 planner 和 execution node 精细控制

例如：

1. `SortNode`、`HashAggregateNode`、`NestedLoopJoinNode` 仍然会持有中间数据
2. 如果 memory quota 没配置，memory tracker 的约束作用会减弱
3. `getAll()` 仍然可能把结果全部拉进内存

但总体上，Calcite 的控制粒度和执行模型，确实比 H2 路径更适合处理热点查询和大结果集。
