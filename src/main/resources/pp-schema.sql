-- Process-plan boards: one table per page (schema themetis_report)

CREATE SCHEMA IF NOT EXISTS themetis_report;
SET search_path TO themetis_report;

CREATE TABLE IF NOT EXISTS pp_completion_rate (
  id BIGSERIAL PRIMARY KEY,
  filter_start_date DATE NOT NULL,
  filter_end_date DATE NOT NULL,
  organization_code VARCHAR(64) NULL,
  grain VARCHAR(32) NOT NULL,
  series_key VARCHAR(128) NULL,
  bucket_key VARCHAR(128) NULL,
  sort_no INT NOT NULL DEFAULT 0,
  metric_num NUMERIC(18, 4) NULL,
  metric_num2 NUMERIC(18, 4) NULL,
  metric_text VARCHAR(512) NULL,
  attrs JSONB NULL
);
CREATE INDEX IF NOT EXISTS idx_pp_completion_rate_filter ON pp_completion_rate (filter_start_date, filter_end_date);

CREATE TABLE IF NOT EXISTS pp_kitting_ops (
  id BIGSERIAL PRIMARY KEY,
  filter_start_date DATE NOT NULL,
  filter_end_date DATE NOT NULL,
  organization_code VARCHAR(64) NULL,
  grain VARCHAR(32) NOT NULL,
  series_key VARCHAR(128) NULL,
  bucket_key VARCHAR(128) NULL,
  sort_no INT NOT NULL DEFAULT 0,
  metric_num NUMERIC(18, 4) NULL,
  metric_num2 NUMERIC(18, 4) NULL,
  metric_text VARCHAR(512) NULL,
  attrs JSONB NULL
);
CREATE INDEX IF NOT EXISTS idx_pp_kitting_ops_filter ON pp_kitting_ops (filter_start_date, filter_end_date);

CREATE TABLE IF NOT EXISTS pp_change_progress (
  id BIGSERIAL PRIMARY KEY,
  filter_start_date DATE NOT NULL,
  filter_end_date DATE NOT NULL,
  organization_code VARCHAR(64) NULL,
  grain VARCHAR(32) NOT NULL,
  series_key VARCHAR(128) NULL,
  bucket_key VARCHAR(128) NULL,
  sort_no INT NOT NULL DEFAULT 0,
  metric_num NUMERIC(18, 4) NULL,
  metric_num2 NUMERIC(18, 4) NULL,
  metric_text VARCHAR(512) NULL,
  attrs JSONB NULL
);
CREATE INDEX IF NOT EXISTS idx_pp_change_progress_filter ON pp_change_progress (filter_start_date, filter_end_date);

CREATE TABLE IF NOT EXISTS pp_wip_monitor (
  id BIGSERIAL PRIMARY KEY,
  filter_start_date DATE NOT NULL,
  filter_end_date DATE NOT NULL,
  organization_code VARCHAR(64) NULL,
  grain VARCHAR(32) NOT NULL,
  series_key VARCHAR(128) NULL,
  bucket_key VARCHAR(128) NULL,
  sort_no INT NOT NULL DEFAULT 0,
  metric_num NUMERIC(18, 4) NULL,
  metric_num2 NUMERIC(18, 4) NULL,
  metric_text VARCHAR(512) NULL,
  attrs JSONB NULL
);
CREATE INDEX IF NOT EXISTS idx_pp_wip_monitor_filter ON pp_wip_monitor (filter_start_date, filter_end_date);

CREATE TABLE IF NOT EXISTS pp_unfinished_wo (
  id BIGSERIAL PRIMARY KEY,
  filter_start_date DATE NOT NULL,
  filter_end_date DATE NOT NULL,
  organization_code VARCHAR(64) NULL,
  grain VARCHAR(32) NOT NULL,
  series_key VARCHAR(128) NULL,
  bucket_key VARCHAR(128) NULL,
  sort_no INT NOT NULL DEFAULT 0,
  metric_num NUMERIC(18, 4) NULL,
  metric_num2 NUMERIC(18, 4) NULL,
  metric_text VARCHAR(512) NULL,
  attrs JSONB NULL
);
CREATE INDEX IF NOT EXISTS idx_pp_unfinished_wo_filter ON pp_unfinished_wo (filter_start_date, filter_end_date);
