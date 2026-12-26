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
