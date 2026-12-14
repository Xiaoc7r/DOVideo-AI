package com.example.server.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AgentCheckpointMapper {

  @Select(
      "SELECT payload FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
  String findPayload(@Param("mediaId") Long mediaId, @Param("checkpointKey") String checkpointKey);

  @Select(
      "SELECT stage FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
  String findStage(@Param("mediaId") Long mediaId, @Param("checkpointKey") String checkpointKey);

  @Insert(
      """
            INSERT INTO agent_checkpoints(media_id, checkpoint_key, stage, payload)
            VALUES(#{mediaId}, #{checkpointKey}, #{stage}, #{payload})
            ON DUPLICATE KEY UPDATE stage = VALUES(stage), payload = VALUES(payload), updated_at = CURRENT_TIMESTAMP(3)
            """)
  void upsert(
      @Param("mediaId") Long mediaId,
      @Param("checkpointKey") String checkpointKey,
      @Param("stage") String stage,
      @Param("payload") String payload);

  @Delete(
      "DELETE FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key LIKE CONCAT(#{prefix}, '%')")
  void deleteByPrefix(@Param("mediaId") Long mediaId, @Param("prefix") String prefix);

  @Delete(
      "DELETE FROM agent_checkpoints WHERE media_id = #{mediaId} AND checkpoint_key = #{checkpointKey}")
  void delete(@Param("mediaId") Long mediaId, @Param("checkpointKey") String checkpointKey);

  @Delete("DELETE FROM agent_checkpoints WHERE media_id = #{mediaId}")
  void deleteByMediaId(@Param("mediaId") Long mediaId);

  @Select("SELECT id FROM media_files WHERE id=#{id} FOR SHARE")
  Long lockMedia(@Param("id") Long id);

  @Select(
      "SELECT run_id FROM analysis_runs WHERE run_id=#{id} AND media_id=#{media} AND attempts=#{attempt} AND lease_until>NOW(3) FOR SHARE")
  String lockDelivery(
      @Param("media") Long media, @Param("id") String id, @Param("attempt") int attempt);

  @Insert(
      """
     INSERT INTO artifact_writes(id,media_id,path,due)
     VALUES (UUID(),#{media},#{path},NOW(3))
     """)
  void retireFrame(@Param("media") Long media, @Param("path") String path);
}
