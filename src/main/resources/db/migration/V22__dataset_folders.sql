-- 数据集文件夹：左侧导航按目录组织数据集，支持多级嵌套。
-- 与看板文件夹（V20）、数据流文件夹（V17）同一套做法：parent_id 自关联，不做排序字段。
CREATE TABLE IF NOT EXISTS cdc_dataset_folder (
  id BIGINT PRIMARY KEY,
  name VARCHAR(120) NOT NULL,
  parent_id BIGINT,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_cdc_dataset_folder_parent ON cdc_dataset_folder(parent_id);

-- 数据集归属的文件夹；NULL 表示留在根目录
ALTER TABLE cdc_dataset ADD COLUMN IF NOT EXISTS folder_id BIGINT;

CREATE INDEX IF NOT EXISTS idx_cdc_dataset_folder ON cdc_dataset(folder_id);
