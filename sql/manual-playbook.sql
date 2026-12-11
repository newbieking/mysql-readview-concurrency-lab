-- ============================================================================
-- MySQL 8.0 InnoDB ReadView 快照读 vs 当前读 手工双终端复现剧本
-- 启动环境：docker compose up -d
-- 连接命令：docker exec -it readview-lab-mysql mysql -uroot -proot readview_lab
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 辅助观测 SQL（在第三个监控终端执行，查看当前 InnoDB 物理行锁 / 间隙锁）
-- ----------------------------------------------------------------------------
SELECT OBJECT_NAME, INDEX_NAME, LOCK_TYPE, LOCK_MODE, LOCK_STATUS, LOCK_DATA
FROM performance_schema.data_locks
WHERE OBJECT_SCHEMA = 'readview_lab'
  AND LOCK_TYPE = 'RECORD';

-- ============================================================================
-- 实验 1：无关表触发首次快照读，钉死整个事务的 ReadView（RR 级别）
-- ============================================================================
-- [准备] UPDATE orders SET status = 'UNPAID' WHERE id = 100;

-- [Session A] T1: 开启事务并顺手查无关表 sys_config（此时 ReadView 已经生成！）
START TRANSACTION;
SELECT * FROM sys_config WHERE cfg_key = 'cancel_enabled';

-- [Session B] T2: 支付订单并提交
START TRANSACTION;
UPDATE orders SET status = 'PAID' WHERE id = 100;
COMMIT;

-- [Session A] T3: 此时再去查 orders，因为复用了 T1 的 ReadView，依然读到 UNPAID！
SELECT id, status FROM orders WHERE id = 100;
-- T4: 若业务基于 UNPAID 直接覆盖写，会把已支付订单改成 CANCELLED
UPDATE orders SET status = 'CANCELLED' WHERE id = 100;
COMMIT;

-- ============================================================================
-- 实验 2：快照读算绝对值覆盖写（丢失更新） vs 相对条件更新
-- ============================================================================
-- [准备] UPDATE account SET balance = 100, version = 0 WHERE id = 1;

-- [Session A] T1: 快照读余额 -> 100
START TRANSACTION;
SELECT balance FROM account WHERE id = 1;

-- [Session B] T2: 快照读 100，内存算 100 - 30 = 70 并提交
START TRANSACTION;
SELECT balance FROM account WHERE id = 1;
UPDATE account SET balance = 70 WHERE id = 1;
COMMIT;

-- [Session A] T3: 基于旧快照 100 算 100 - 50 = 50 并覆盖写 -> B 的 30 扣款凭空消失
UPDATE account SET balance = 50 WHERE id = 1;
COMMIT;

-- [正确改法] 相对条件更新：
-- UPDATE account SET balance = balance - 50 WHERE id = 1 AND balance >= 50;

-- ============================================================================
-- 实验 3：当前读击穿快照读边界，引发幻行实体化暴露
-- ============================================================================
-- [准备] DELETE FROM orders WHERE user_id = 2;

-- [Session A] T1: 首次快照读，确认 user_id = 2 没有任何记录（0 rows）
START TRANSACTION;
SELECT * FROM orders WHERE user_id = 2;

-- [Session B] T2: 插入新订单 id = 201 并提交
INSERT INTO orders (id, user_id, status, amount, version) VALUES (201, 2, 'INIT', 50, 0);

-- [Session A] T3: 执行当前读更新（无视 ReadView，命中 id = 201 并改写 DB_TRX_ID 为 A）
UPDATE orders SET status = 'CLOSED' WHERE user_id = 2;
-- T4: 再次快照读 -> 突然查出了 id = 201！
SELECT * FROM orders WHERE user_id = 2;
COMMIT;

-- ============================================================================
-- 实验 4：跨行不变量被击穿（写偏斜 Write Skew）
-- ============================================================================
-- [准备] UPDATE doctors SET on_call = 1 WHERE shift_date = '2026-12-11';

-- [Session A] T1: 快照读在岗人数 -> 2 (> 1)
START TRANSACTION;
SELECT COUNT(*) FROM doctors WHERE shift_date = '2026-12-11' AND on_call = 1;

-- [Session B] T2: 快照读在岗人数 -> 2 (> 1)
START TRANSACTION;
SELECT COUNT(*) FROM doctors WHERE shift_date = '2026-12-11' AND on_call = 1;

-- [Session A] T3: Alice 下班并提交（只锁 Alice 行）
UPDATE doctors SET on_call = 0 WHERE shift_date = '2026-12-11' AND name = 'Alice';
COMMIT;

-- [Session B] T4: Bob 下班并提交（只锁 Bob 行，无锁冲突！最终在岗人数 = 0）
UPDATE doctors SET on_call = 0 WHERE shift_date = '2026-12-11' AND name = 'Bob';
COMMIT;
