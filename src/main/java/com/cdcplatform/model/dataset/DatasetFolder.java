package com.cdcplatform.model.dataset;

/** 数据集文件夹。{@code parentId} 为 null 表示挂在根目录下。 */
public record DatasetFolder(long id, String name, Long parentId) {
}
