-- ============================================================================
-- 历史库补列脚本（幂等，可重复执行）
--
-- 为什么需要它：
--   schema.sql 已从「DROP TABLE + CREATE TABLE」改为「CREATE TABLE IF NOT EXISTS」，
--   目的是让每次启动不再清空用户的会话与账号（见该文件头部说明）。
--   但这样一来，**已存在的表不会再被重建**，后续版本新增的列也就不会自动补上。
--   老库（升级前建的）因此会缺 user_id / deleted_at 等列，表现为启动后报：
--       Unknown column 'user_id' in 'field list'
--
-- 怎么用（三选一，任选其一执行一次即可；重复执行不会报错）：
--   1) Docker 部署：
--        docker exec -i <mysql容器名> mysql -uroot -p<口令> <库名> < 本文件
--   2) 本机 MySQL：
--        mysql -uroot -p <库名> < backend/doc/migrate-upgrade.sql
--   3) Navicat / DataGrip 等客户端里打开本文件直接执行
--
-- 幂等原理：
--   MySQL 8.0 不支持 ADD COLUMN IF NOT EXISTS，故用 information_schema 判断 +
--   PREPARE 动态执行。列已存在则整条语句为空操作，因此可以反复执行。
--
-- 全新安装的库不需要跑本脚本（schema.sql 建表时已含全部列）。
-- ============================================================================

SET NAMES utf8mb4;

-- ---------------------------------------------------------------------------
-- 动态补列存储过程所需的权限：CREATE ROUTINE / EXECUTE（root 默认具备）
-- ---------------------------------------------------------------------------
DROP PROCEDURE IF EXISTS harness_add_column;

DELIMITER $$

CREATE PROCEDURE harness_add_column(
    IN p_table VARCHAR(64),
    IN p_column VARCHAR(64),
    IN p_definition TEXT
)
BEGIN
    -- 表不存在时直接跳过：这类库交给 schema.sql 建表即可，不需要补列
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = p_table) THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                       WHERE table_schema = DATABASE()
                         AND table_name = p_table
                         AND column_name = p_column) THEN
            SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD COLUMN `', p_column, '` ', p_definition);
            PREPARE stmt FROM @ddl;
            EXECUTE stmt;
            DEALLOCATE PREPARE stmt;
        END IF;
    END IF;
END$$

DELIMITER ;

-- ---------------------------------------------------------------------------
-- 按用户隔离：各业务表补 user_id（NULL = 升级前的历史数据，普通用户不可见）
-- ---------------------------------------------------------------------------
CALL harness_add_column('agent_memory', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('app_config', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底''');

CALL harness_add_column('mcp_server', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('model_provider', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史全局配置，仅作兜底''');

CALL harness_add_column('object_storage', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('remote_policy', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('remote_server', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('skill', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('vision_config', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

CALL harness_add_column('workspace', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属用户（sys_user.id）；NULL=历史数据，普通用户不可见''');

-- ---------------------------------------------------------------------------
-- 会话：归属人 + 软删除（「最近删除」功能依赖 deleted_at）
-- ---------------------------------------------------------------------------
CALL harness_add_column('chat_session', 'user_id',
    'bigint NULL DEFAULT NULL COMMENT ''归属人 id（sys_user.id；NULL=升级前的历史无主会话，不对普通用户可见）''');

CALL harness_add_column('chat_session', 'deleted_at',
    'datetime NULL DEFAULT NULL COMMENT ''软删除时间（NULL=未删除）：移入「最近删除」，可恢复或彻底删除''');

-- ---------------------------------------------------------------------------
-- 项目群：软删除
-- ---------------------------------------------------------------------------
CALL harness_add_column('team_group', 'deleted_at',
    'datetime NULL DEFAULT NULL COMMENT ''软删除时间；NULL=未删除''');

-- ---------------------------------------------------------------------------
-- 补齐依赖上述列的索引（同样是幂等：已有同名索引则跳过）
-- ---------------------------------------------------------------------------
DROP PROCEDURE IF EXISTS harness_add_index;

DELIMITER $$

CREATE PROCEDURE harness_add_index(
    IN p_table VARCHAR(64),
    IN p_index VARCHAR(64),
    IN p_definition TEXT
)
BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.tables
               WHERE table_schema = DATABASE() AND table_name = p_table) THEN
        IF NOT EXISTS (SELECT 1 FROM information_schema.statistics
                       WHERE table_schema = DATABASE()
                         AND table_name = p_table
                         AND index_name = p_index) THEN
            SET @ddl = CONCAT('ALTER TABLE `', p_table, '` ADD ', p_definition);
            PREPARE stmt FROM @ddl;
            EXECUTE stmt;
            DEALLOCATE PREPARE stmt;
        END IF;
    END IF;
END$$

DELIMITER ;

-- 会话列表按「用户 + 删除状态 + 更新时间」翻页，缺索引会退化成全表扫描
CALL harness_add_index('chat_session', 'idx_user_deleted_updated',
    'INDEX `idx_user_deleted_updated`(`user_id` ASC, `deleted_at` ASC, `updated_at` ASC)');
CALL harness_add_index('chat_session', 'idx_deleted_updated',
    'INDEX `idx_deleted_updated`(`deleted_at` ASC, `updated_at` ASC)');

CALL harness_add_index('agent_memory', 'idx_user_scope_hash',
    'UNIQUE INDEX `idx_user_scope_hash`(`user_id` ASC, `scope` ASC, `content_hash` ASC)');
CALL harness_add_index('agent_memory', 'idx_enabled',
    'INDEX `idx_enabled`(`enabled` ASC, `hits` ASC)');

CALL harness_add_index('workspace', 'idx_user', 'INDEX `idx_user`(`user_id` ASC)');
CALL harness_add_index('mcp_server', 'idx_user', 'INDEX `idx_user`(`user_id` ASC)');
CALL harness_add_index('object_storage', 'idx_user', 'INDEX `idx_user`(`user_id` ASC)');
CALL harness_add_index('remote_server', 'idx_user', 'INDEX `idx_user`(`user_id` ASC)');
CALL harness_add_index('skill', 'idx_user', 'INDEX `idx_user`(`user_id` ASC)');
CALL harness_add_index('app_config', 'uk_user', 'UNIQUE INDEX `uk_user`(`user_id` ASC)');

-- 清理临时存储过程，不留任何对象在库里
DROP PROCEDURE IF EXISTS harness_add_column;
DROP PROCEDURE IF EXISTS harness_add_index;