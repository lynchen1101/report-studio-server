-- Material plan ops board: one physical table per page (schema themetis_report)

CREATE SCHEMA IF NOT EXISTS themetis_report;
SET search_path TO themetis_report;

CREATE TABLE IF NOT EXISTS mpo_pr_release (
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
CREATE INDEX IF NOT EXISTS idx_mpo_pr_release_filter ON mpo_pr_release (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_pr_release_grain ON mpo_pr_release (grain);

CREATE TABLE IF NOT EXISTS mpo_forecast_release (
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
CREATE INDEX IF NOT EXISTS idx_mpo_forecast_release_filter ON mpo_forecast_release (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_forecast_release_grain ON mpo_forecast_release (grain);

CREATE TABLE IF NOT EXISTS mpo_call_release (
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
CREATE INDEX IF NOT EXISTS idx_mpo_call_release_filter ON mpo_call_release (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_call_release_grain ON mpo_call_release (grain);

CREATE TABLE IF NOT EXISTS mpo_urgent_qty (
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
CREATE INDEX IF NOT EXISTS idx_mpo_urgent_qty_filter ON mpo_urgent_qty (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_urgent_qty_grain ON mpo_urgent_qty (grain);

CREATE TABLE IF NOT EXISTS mpo_plan_wave_rate (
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
CREATE INDEX IF NOT EXISTS idx_mpo_plan_wave_rate_filter ON mpo_plan_wave_rate (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_plan_wave_rate_grain ON mpo_plan_wave_rate (grain);

CREATE TABLE IF NOT EXISTS mpo_demand_fulfill_rate (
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
CREATE INDEX IF NOT EXISTS idx_mpo_demand_fulfill_rate_filter ON mpo_demand_fulfill_rate (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_demand_fulfill_rate_grain ON mpo_demand_fulfill_rate (grain);

CREATE TABLE IF NOT EXISTS mpo_commit_achieve_rate (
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
CREATE INDEX IF NOT EXISTS idx_mpo_commit_achieve_rate_filter ON mpo_commit_achieve_rate (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_commit_achieve_rate_grain ON mpo_commit_achieve_rate (grain);

CREATE TABLE IF NOT EXISTS mpo_manual_rp_stat (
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
CREATE INDEX IF NOT EXISTS idx_mpo_manual_rp_stat_filter ON mpo_manual_rp_stat (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_manual_rp_stat_grain ON mpo_manual_rp_stat (grain);

DROP TABLE IF EXISTS mpo_mrp_accuracy_detail;
CREATE TABLE mpo_mrp_accuracy_detail (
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
CREATE INDEX IF NOT EXISTS idx_mpo_mrp_accuracy_detail_filter ON mpo_mrp_accuracy_detail (filter_start_date, filter_end_date, organization_code);
CREATE INDEX IF NOT EXISTS idx_mpo_mrp_accuracy_detail_grain ON mpo_mrp_accuracy_detail (grain);