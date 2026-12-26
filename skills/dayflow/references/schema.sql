-- Dayflow v7. All DATETIME values are UTC; task_date and wake_date are Asia/Shanghai.
CREATE TABLE IF NOT EXISTS la_task_templates (
  id CHAR(36) PRIMARY KEY,
  space ENUM('life','work') NOT NULL DEFAULT 'life',
  title VARCHAR(200) NOT NULL,
  content TEXT NOT NULL,
  tutorial LONGTEXT NULL,
  task_value TEXT NULL,
  minimum_goal TEXT NULL,
  completion_standard TEXT NULL,
  start_action TEXT NULL,
  estimated_minutes SMALLINT UNSIGNED NULL,
  steps LONGTEXT NULL,
  recurrence ENUM('once','daily','weekly') NOT NULL DEFAULT 'once',
  start_date DATE NOT NULL,
  weekdays VARCHAR(13) NOT NULL DEFAULT '',
  sort_order INT NOT NULL DEFAULT 0,
  active BOOLEAN NOT NULL DEFAULT TRUE,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  INDEX task_schedule (active, start_date)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS la_task_days (
  id VARCHAR(47) PRIMARY KEY,
  template_id CHAR(36) NOT NULL,
  task_date DATE NOT NULL,
  carried_from_date DATE NULL,
  space ENUM('life','work') NOT NULL DEFAULT 'life',
  title VARCHAR(200) NOT NULL,
  content TEXT NOT NULL,
  tutorial LONGTEXT NULL,
  task_value TEXT NULL,
  minimum_goal TEXT NULL,
  completion_standard TEXT NULL,
  start_action TEXT NULL,
  estimated_minutes SMALLINT UNSIGNED NULL,
  steps LONGTEXT NULL,
  sort_order INT NOT NULL DEFAULT 0,
  waiting BOOLEAN NOT NULL DEFAULT FALSE,
  completed_at DATETIME(3) NULL,
  step_progress LONGTEXT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY task_occurrence (template_id, task_date),
  INDEX day_order (task_date, sort_order),
  FOREIGN KEY (template_id) REFERENCES la_task_templates(id)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS la_focus_sessions (
  id CHAR(36) PRIMARY KEY,
  task_day_id VARCHAR(47) NULL,
  space ENUM('life','work') NOT NULL DEFAULT 'life',
  task_title VARCHAR(200) NOT NULL,
  kind ENUM('focus','rest') NOT NULL,
  planned_seconds INT UNSIGNED NOT NULL,
  actual_seconds INT UNSIGNED NOT NULL,
  status ENUM('completed','interrupted') NOT NULL,
  started_at DATETIME(3) NOT NULL,
  ended_at DATETIME(3) NOT NULL,
  INDEX focus_history (started_at),
  INDEX task_focus (task_day_id),
  FOREIGN KEY (task_day_id) REFERENCES la_task_days(id)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- A night belongs to its Shanghai wake date, falling back to the monitoring end.
-- Multiple recordings per day are possible, including interrupted attempts.
CREATE TABLE IF NOT EXISTS la_sleep_sessions (
  id CHAR(36) PRIMARY KEY,
  started_at DATETIME(3) NOT NULL,
  ended_at DATETIME(3) NOT NULL,
  wake_date DATE NOT NULL,
  coverage_pct DOUBLE NOT NULL,
  hr_coverage_pct DOUBLE NOT NULL,
  reason VARCHAR(64) NOT NULL,
  sleep_start DATETIME(3) NULL,
  wake_at DATETIME(3) NULL,
  sleep_seconds INT UNSIGNED NOT NULL,
  awake_seconds INT UNSIGNED NOT NULL,
  night_hr DOUBLE NULL,
  valid BOOLEAN NOT NULL,
  model VARCHAR(128) NOT NULL,
  INDEX sleep_history (wake_date, started_at)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- UTC epoch milliseconds identify each 30-second feature window within a session.
CREATE TABLE IF NOT EXISTS la_sleep_epochs (
  session_id CHAR(36) NOT NULL,
  start_ms BIGINT NOT NULL,
  acc_mean DOUBLE NULL,
  acc_std DOUBLE NULL,
  acc_max DOUBLE NULL,
  hr DOUBLE NULL,
  hr_std DOUBLE NULL,
  worn BOOLEAN NULL,
  acc_count INT UNSIGNED NOT NULL,
  hr_count INT UNSIGNED NOT NULL,
  stage ENUM('unknown','wake','sleep','light','deep','rem') NOT NULL,
  confidence DOUBLE NULL,
  PRIMARY KEY (session_id, start_ms),
  FOREIGN KEY (session_id) REFERENCES la_sleep_sessions(id)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS la_sleep_recovery (
  session_id CHAR(36) PRIMARY KEY,
  level VARCHAR(32) NOT NULL,
  baseline_nights INT UNSIGNED NOT NULL,
  details LONGTEXT NOT NULL,
  FOREIGN KEY (session_id) REFERENCES la_sleep_sessions(id)
) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
