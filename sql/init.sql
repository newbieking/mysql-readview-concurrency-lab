CREATE DATABASE IF NOT EXISTS readview_lab DEFAULT CHARACTER SET utf8mb4;
USE readview_lab;

CREATE TABLE IF NOT EXISTS sys_config (
    cfg_key   VARCHAR(64) PRIMARY KEY,
    cfg_value VARCHAR(128) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS orders (
    id      BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    status  VARCHAR(32) NOT NULL,
    amount  INT NOT NULL DEFAULT 100,
    version INT NOT NULL DEFAULT 0,
    KEY idx_user_status (user_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS unique_orders (
    id      BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    biz_no  VARCHAR(64) NOT NULL,
    status  VARCHAR(32) NOT NULL,
    UNIQUE KEY uk_user_biz (user_id, biz_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS account (
    id      BIGINT PRIMARY KEY,
    balance INT NOT NULL,
    version INT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS shift_schedule (
    shift_date DATE PRIMARY KEY,
    min_on_call INT NOT NULL DEFAULT 1
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS doctors (
    id         BIGINT PRIMARY KEY,
    shift_date DATE NOT NULL,
    name       VARCHAR(32) NOT NULL,
    on_call    TINYINT(1) NOT NULL DEFAULT 1,
    version    INT NOT NULL DEFAULT 0,
    KEY idx_shift_date (shift_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO sys_config (cfg_key, cfg_value) VALUES ('cancel_enabled', 'true');
INSERT IGNORE INTO orders (id, user_id, status, amount, version) VALUES (100, 1, 'UNPAID', 100, 0);
INSERT IGNORE INTO account (id, balance, version) VALUES (1, 100, 0);
INSERT IGNORE INTO shift_schedule (shift_date, min_on_call) VALUES ('2026-12-11', 1);
INSERT IGNORE INTO doctors (id, shift_date, name, on_call, version) VALUES
    (1, '2026-12-11', 'Alice', 1, 0),
    (2, '2026-12-11', 'Bob', 1, 0);
