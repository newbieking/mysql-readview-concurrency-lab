# mysql-readview-concurrency-lab

MySQL 8.0 InnoDB **ReadView 快照读与当前读并发陷阱** 配套实验仓库。

基于 **Java 17 + Spring Boot 3.4 + JdbcTemplate + Redisson + 真实 MySQL 8.0（Testcontainers）**，通过 `CountDownLatch` 精确编排双事务交错时序，100% 确定性复现并发异常并验证对应修复方案；同时提供 `docker-compose.yml` 与双终端手工 SQL 复现剧本。

> 配套博客：《MySQL 快照读与当前读的并发陷阱：从锁与事务边界到 ReadView 一致性实践》

## 技术选型说明

- **真实 MySQL 8.0.36（拒绝 H2 内存库）**：准确还原 InnoDB 事务级 `ReadView`、`DB_TRX_ID` 改写、间隙锁（Gap Lock）与 `performance_schema.data_locks` 物理锁观测。
- **`JdbcTemplate` 直连 SQL（拒绝 ORM 缓存干扰）**：规避 JPA 一级缓存、延迟 Flush 或 MyBatis Session 级缓存掩盖真实数据库快照行为。
- **Redisson + Redis 7.2**：真实演示分布式锁与 `@Transactional` 嵌套顺序及旁路写穿透。

## 快速运行（Testcontainers 一键执行）

确保本地已启动 Docker，然后直接执行：

```bash
mvn test
```

测试基类 `BaseLabTest` 会自动拉起独立的 `mysql:8.0.36` 与 `redis:7.2-alpine` 容器，依次运行全部 5 组实验并在结束后自动清理容器。

## 实验清单

| 测试类 | 复现场景（Bug） | 验证方案（Fix / 对照） |
| :--- | :--- | :--- |
| `Case01_LockTxBoundaryTest` | 外层 `@Transactional(RR)` 先查无关表 `sys_config` 生成 `ReadView`，击穿内层分布式锁；旁路写入穿透应用层锁 | 锁闭环下 `lock { tx { ... } }` 成立；外层改 `READ COMMITTED` 重建视图；`WHERE status = 'UNPAID'` 条件更新兜底 |
| `Case02_LostUpdateTest` | 快照读算绝对值覆盖写导致丢失更新（`100 - 30 - 50` 余额剩 `50`） | 相对条件更新 `balance = balance - ? WHERE balance >= ?`；单行 `version` 乐观锁（CAS） |
| `Case03_PhantomExposureTest` | T1 快照读 0 行 → T3 当前读 `UPDATE` 改写 `DB_TRX_ID` → T4 快照读突然暴露幻行 | 判空插入场景依靠数据库 `UNIQUE KEY` 兜底防重 |
| `Case04_WriteSkewTest` | 医生值班表跨行判断导致写偏斜（最终 0 人在岗）；**反证单行 `version` CAS 对写偏斜完全无效** | **冲突实体化**：锁定公共父行 `shift_schedule` 将跨行冲突收敛为单行互斥 |
| `Case05_InnoDbDataLocksObservationTest` | 实测观测 `performance_schema.data_locks` | 对比普通 `SELECT`（无锁）、主键 `FOR UPDATE`（`X,REC_NOT_GAP`）、二级索引 RR `FOR UPDATE`（带 `X,GAP`）与 RC `FOR UPDATE`（无 `GAP`） |

## 手工双终端 SQL 复现（Docker Compose）

如果想直接用 MySQL 客户端体验双 Session 交错执行：

```bash
# 1. 启动独立的 MySQL 8.0 (13306) 与 Redis (16379)，自动执行 sql/init.sql
docker compose up -d

# 2. 打开两个终端分别连入 MySQL，按 sql/manual-playbook.sql 逐步执行
docker exec -it readview-lab-mysql mysql -uroot -proot readview_lab

# 3. 实验完毕后清理
docker compose down -v
```
