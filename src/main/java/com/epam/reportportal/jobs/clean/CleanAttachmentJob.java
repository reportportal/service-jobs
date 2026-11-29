package com.epam.reportportal.jobs.clean;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Moving data from attachment table to attachment_deletion by storage policy for future deletion that attachment from
 * storage by another job.
 *
 * @author <a href="mailto:pavel_bortnik@epam.com">Pavel Bortnik</a>
 */
@Service
public class CleanAttachmentJob extends BaseCleanJob {

  private static final String MOVING_QUERY =
      """
      WITH moved_rows AS (
        DELETE FROM attachment\s
        WHERE project_id = ?\s
        AND creation_date <= ?::TIMESTAMP\s
        AND NOT EXISTS (
          SELECT 1 FROM launch WHERE launch.id = attachment.launch_id
            AND launch.retention_policy='IMPORTANT'
        )\s
        RETURNING *
      )
      INSERT INTO attachment_deletion (id, file_id, thumbnail_id, creation_attachment_date,
        deletion_date)
      SELECT id, file_id, thumbnail_id, creation_date, NOW() AT TIME ZONE 'UTC' FROM moved_rows;
      """;

  private static final String MOVE_TMS_ATTACHMENTS =
      """
      WITH moved_rows AS (
        DELETE FROM tms_attachment a
        WHERE a.project_id = ?
          AND a.created_at <= ?::TIMESTAMP
          AND EXISTS (SELECT 1 FROM tms_test_case_execution_comment_attachment x
                      JOIN tms_test_case_execution_comment c ON c.id = x.execution_comment_id
                      JOIN tms_test_case_execution e ON e.id = c.execution_id
                      JOIN launch l ON l.id = e.launch_id
                      WHERE x.attachment_id = a.id AND l.retention_policy <> 'IMPORTANT')
        RETURNING a.path_to_file, a.thumbnail_path, a.created_at
      )
      INSERT INTO attachment_deletion (id, file_id, thumbnail_id, creation_attachment_date, deletion_date)
      SELECT nextval('attachment_id_seq'), path_to_file, thumbnail_path, created_at, NOW() AT TIME ZONE 'UTC'
      FROM moved_rows
      """;

  public CleanAttachmentJob(JdbcTemplate jdbcTemplate) {
    super(jdbcTemplate);
  }

  @Override
  @Scheduled(cron = "${rp.environment.variable.clean.attachment.cron}")
  @SchedulerLock(name = "cleanAttachment", lockAtMostFor = "24h")
  public void execute() {
    moveAttachments();
  }

  void moveAttachments() {
    getProjectsWithAttribute(KEEP_SCREENSHOTS).forEach((projectId, duration) -> {
      LocalDateTime lessThanDate = LocalDateTime.now(ZoneOffset.UTC).minus(duration);
      int movedCount = jdbcTemplate.update(MOVING_QUERY, projectId, lessThanDate);
      int movedTmsCount = jdbcTemplate.update(MOVE_TMS_ATTACHMENTS, projectId, lessThanDate);
      LOGGER.info(
          "Moved {} attachments and {} TMS attachments to the deletion table for project {}, lessThanDate {} ",
          movedCount, movedTmsCount, projectId, lessThanDate
      );
    });
  }
}
