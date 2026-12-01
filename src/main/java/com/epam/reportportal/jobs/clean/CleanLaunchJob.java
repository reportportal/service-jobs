package com.epam.reportportal.jobs.clean;

import com.epam.reportportal.analyzer.index.IndexerServiceClient;
import com.epam.reportportal.elastic.SearchEngineClient;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * @author <a href="mailto:pavel_bortnik@epam.com">Pavel Bortnik</a>
 */
@Service
public class CleanLaunchJob extends BaseCleanJob {

  private static final String IDS_PARAM = "ids";
  private static final String PROJECT_ID_PARAM = "projectId";
  private static final String START_TIME_PARAM = "startTime";
  private static final String SELECT_LAUNCH_ID_QUERY =
      """
          SELECT id FROM launch
          WHERE project_id = :projectId
            AND start_time <= :startTime::TIMESTAMP
            AND retention_policy = 'REGULAR'
          """;
  private static final String SELECT_MANUAL_LAUNCH_ID_QUERY =
      "SELECT id FROM launch WHERE id IN (:ids) AND launch_type = 'MANUAL'";
  private static final String DELETE_CLUSTER_QUERY =
      "DELETE FROM clusters WHERE clusters.launch_id IN (:ids);";
  private static final String DELETE_LAUNCH_QUERY = "DELETE FROM launch WHERE id IN (:ids);";
  /**
   * Moves attachments of the launches to attachment_deletion, so the files are removed from the storage by
   * {@link CleanStorageJob}. The attachment table has no foreign key to launch, so its rows are not removed with the
   * launch.
   */
  private static final String MOVE_ATTACHMENTS_QUERY =
      """
      WITH moved_rows AS (
        DELETE FROM attachment
        WHERE launch_id IN (:ids)
        RETURNING id, file_id, thumbnail_id, creation_date
      )
      INSERT INTO attachment_deletion (id, file_id, thumbnail_id, creation_attachment_date, deletion_date)
      SELECT id, file_id, thumbnail_id, creation_date, NOW() AT TIME ZONE 'UTC'
      FROM moved_rows
      """;
  /**
   * Moves attachments of the launches' TMS test executions to attachment_deletion, so the files are removed from the
   * storage by {@link CleanStorageJob}. The link rows are removed by the cascade from tms_attachment.
   */
  private static final String MOVE_TMS_ATTACHMENTS_QUERY =
      """
          WITH moved_rows AS (
            DELETE FROM tms_attachment a
            WHERE a.id IN (
              SELECT x.attachment_id
              FROM tms_test_case_execution_comment_attachment x
              JOIN tms_test_case_execution_comment c ON c.id = x.execution_comment_id
              JOIN tms_test_case_execution e ON e.id = c.execution_id
              WHERE e.launch_id IN (:ids))
            RETURNING a.path_to_file, a.thumbnail_path, a.created_at
          )
          INSERT INTO attachment_deletion (id, file_id, thumbnail_id, creation_attachment_date, deletion_date)
          SELECT nextval('attachment_id_seq'), path_to_file, thumbnail_path, created_at, NOW() AT TIME ZONE 'UTC'
          FROM moved_rows
          """;
  private static final String DELETE_TMS_EXECUTION_COMMENTS_QUERY =
      """
          DELETE FROM tms_test_case_execution_comment
          WHERE execution_id IN (SELECT id FROM tms_test_case_execution WHERE launch_id IN (:ids))
          """;
  private static final String DELETE_TMS_STEP_EXECUTIONS_QUERY =
      "DELETE FROM tms_step_execution WHERE launch_id IN (:ids)";
  private static final String DELETE_TMS_FOLDER_TEST_ITEMS_QUERY =
      "DELETE FROM tms_test_folder_test_item WHERE launch_id IN (:ids)";
  private static final String DELETE_TMS_EXECUTIONS_QUERY =
      "DELETE FROM tms_test_case_execution WHERE launch_id IN (:ids)";
  private final Integer batchSize;
  private final NamedParameterJdbcTemplate namedParameterJdbcTemplate;
  private final CleanLogJob cleanLogJob;
  private final IndexerServiceClient indexerServiceClient;
  private final SearchEngineClient searchEngineClient;

  public CleanLaunchJob(
      @Value("${rp.environment.variable.batch-size:10000}") Integer batchSize,
      JdbcTemplate jdbcTemplate, NamedParameterJdbcTemplate namedParameterJdbcTemplate,
      CleanLogJob cleanLogJob, IndexerServiceClient indexerServiceClient,
      SearchEngineClient searchEngineClient) {
    super(jdbcTemplate);
    this.namedParameterJdbcTemplate = namedParameterJdbcTemplate;
    this.cleanLogJob = cleanLogJob;
    this.indexerServiceClient = indexerServiceClient;
    this.searchEngineClient = searchEngineClient;
    this.batchSize = batchSize > 65535 ? 65535 : batchSize;
  }

  @Override
  @Scheduled(cron = "${rp.environment.variable.clean.launch.cron}")
  @SchedulerLock(name = "cleanLaunch", lockAtMostFor = "24h")
  public void execute() {
    getProjectsWithAttribute(KEEP_LAUNCHES)
        .forEach(this::removeLaunches);
    cleanLogJob.removeLogs();
  }

  private void removeLaunches(Long projectId, Duration duration) {
    try {
      final LocalDateTime lessThanDate = LocalDateTime.now(ZoneOffset.UTC).minus(duration);
      final List<Long> allLaunchIds = getLaunchIds(projectId, lessThanDate);

      for (int i = 0; i < allLaunchIds.size(); i += batchSize) {
        final List<Long> launchIds = allLaunchIds.subList(i, Math.min(i + batchSize, allLaunchIds.size()));
        // launch rows are deleted below, so the manual ones have to be selected before that
        final List<Long> manualLaunchIds = getManualLaunchIds(launchIds);
        // the launch delete cascades to the TMS executions and their attachment links, so it has to go last
        if (!manualLaunchIds.isEmpty()) {
          removeTmsData(manualLaunchIds, projectId);
        }
        deleteClusters(launchIds);
        final int deleted = namedParameterJdbcTemplate.update(DELETE_LAUNCH_QUERY,
            Map.of(IDS_PARAM, launchIds));
        LOGGER.info("Delete {} launches for project {}", deleted, projectId);
        // to avoid an error message in the analyzer log, doesn't find the index
        if (deleted > 0) {
          moveAttachments(launchIds, projectId);
          indexerServiceClient.removeFromIndexLessThanLaunchDate(projectId, lessThanDate);
          LOGGER.info("Send message for deletion to analyzer for project {}", projectId);
          deleteLogsFromSearchEngineByLaunchIdsAndProjectId(launchIds, projectId);

        }
      }
    } catch (Exception e) {
      LOGGER.error("Error occurred while removing launches for project {}", projectId, e);
    }
  }


  private void deleteLogsFromSearchEngineByLaunchIdsAndProjectId(List<Long> launchIds,
      Long projectId) {
    for (Long launchId : launchIds) {
      searchEngineClient.deleteLogsByLaunchIdAndProjectId(launchId, projectId);
      LOGGER.info("Delete logs from ES by launch {} and project {}", launchId, projectId);
    }
  }

  private List<Long> getLaunchIds(Long projectId, LocalDateTime lessThanDate) {
    return namedParameterJdbcTemplate.queryForList(SELECT_LAUNCH_ID_QUERY,
        Map.of(PROJECT_ID_PARAM, projectId, START_TIME_PARAM, lessThanDate), Long.class
    );
  }

  private List<Long> getManualLaunchIds(List<Long> launchIds) {
    return namedParameterJdbcTemplate.queryForList(SELECT_MANUAL_LAUNCH_ID_QUERY,
        Map.of(IDS_PARAM, launchIds), Long.class);
  }

  /**
   * Removes the TMS data of manual launches that are about to be deleted. It must run before the launch delete: that
   * delete cascades to tms_test_case_execution and from there to the comments and their attachment links, after which
   * the tms_attachment rows can no longer be found and would stay in the table and in the storage. Attachments go first,
   * as they are found through the executions, and their links are removed by the cascade from tms_attachment.
   */
  private void removeTmsData(List<Long> launchIds, Long projectId) {
    final Map<String, Object> params = Map.of(IDS_PARAM, launchIds);
    final int attachments = namedParameterJdbcTemplate.update(MOVE_TMS_ATTACHMENTS_QUERY, params);
    namedParameterJdbcTemplate.update(DELETE_TMS_EXECUTION_COMMENTS_QUERY, params);
    namedParameterJdbcTemplate.update(DELETE_TMS_STEP_EXECUTIONS_QUERY, params);
    namedParameterJdbcTemplate.update(DELETE_TMS_FOLDER_TEST_ITEMS_QUERY, params);
    final int executions = namedParameterJdbcTemplate.update(DELETE_TMS_EXECUTIONS_QUERY, params);
    LOGGER.info("Removed {} TMS executions and moved {} TMS attachments to the deletion table for project {}",
        executions, attachments, projectId);
  }

  private void moveAttachments(List<Long> launchIds, Long projectId) {
    final int moved = namedParameterJdbcTemplate.update(MOVE_ATTACHMENTS_QUERY, Map.of(IDS_PARAM, launchIds));
    LOGGER.info("Moved {} attachments of deleted launches to the deletion table for project {}", moved, projectId);
  }

  private void deleteClusters(List<Long> launchIds) {
    namedParameterJdbcTemplate.update(DELETE_CLUSTER_QUERY, Map.of(IDS_PARAM, launchIds));
  }
}
