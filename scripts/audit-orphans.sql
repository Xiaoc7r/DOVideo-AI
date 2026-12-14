-- Run on a replica or a snapshot. Counts only. Pending cleanup is excluded.
START TRANSACTION READ ONLY;
WITH related AS (
  SELECT 'context' AS kind, media_id FROM agent_checkpoints WHERE checkpoint_key='media:context'
  UNION ALL SELECT 'other_checkpoint',media_id FROM agent_checkpoints WHERE checkpoint_key<>'media:context'
  UNION ALL SELECT 'analysis_run',media_id FROM analysis_runs
  UNION ALL SELECT 'analysis_latest',media_id FROM analysis_latest
  UNION ALL SELECT 'failed_analysis',media_id FROM failed_analysis_tasks WHERE media_id>0
  UNION ALL SELECT 'transcription',media_id FROM transcription_jobs
  UNION ALL SELECT 'import_receipt',media_id FROM link_imports WHERE media_id IS NOT NULL
)
SELECT kind, COUNT(*) AS rows_without_parent, COUNT(DISTINCT r.media_id) AS affected_media
FROM related r LEFT JOIN media_files m ON m.id=r.media_id
LEFT JOIN media_cleanup q ON q.media_id=r.media_id
WHERE m.id IS NULL AND q.media_id IS NULL
GROUP BY kind;
SELECT COUNT(*) AS overdue_remote_writes FROM artifact_writes WHERE due<=NOW(3);
SELECT COUNT(*) AS overdue_import_uploads FROM import_uploads WHERE due<=NOW(3);
COMMIT;
