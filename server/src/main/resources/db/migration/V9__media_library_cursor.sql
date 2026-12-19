-- /media/list uses WHERE user_id = ? AND id < ? ORDER BY id DESC LIMIT ?.
-- A manually provisioned equivalent index on a legacy installation is sufficient.
SET @media_cursor_index_exists = (
    SELECT COUNT(*) FROM (
        SELECT index_name
        FROM information_schema.statistics
        WHERE table_schema = DATABASE() AND table_name = 'media_files'
          AND is_visible = 'YES' AND seq_in_index <= 2
        GROUP BY index_name
        HAVING GROUP_CONCAT(column_name ORDER BY seq_in_index) = 'user_id,id'
    ) AS compatible_indexes
);
SET @media_cursor_ddl = IF(
    @media_cursor_index_exists = 0,
    'ALTER TABLE media_files ADD INDEX idx_media_user_cursor(user_id,id), ALGORITHM=INPLACE, LOCK=NONE',
    'SELECT 1'
);
PREPARE media_cursor_statement FROM @media_cursor_ddl;
EXECUTE media_cursor_statement;
DEALLOCATE PREPARE media_cursor_statement;
