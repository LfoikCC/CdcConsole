package com.cdcplatform;

import com.cdcplatform.model.dataset.Dataset;
import com.cdcplatform.repository.DatasetRepository;
import com.cdcplatform.service.dataset.DatasetService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 数据集文件夹：按目录过滤、移动，删除目录时子目录与数据集上移而不是被删。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:dataset-folder-test;DB_CLOSE_DELAY=-1",
        "cdc.cache.directory=target/test-dataset-folder-cache"
})
class DatasetFolderTest {

    @Autowired
    DatasetService datasets;
    @Autowired
    DatasetRepository repository;

    private long dataset(String name) {
        return dataset(name, "TABLE");
    }

    private long dataset(String name, String type) {
        return repository.create(new Dataset(null, name, "", type, null, "DWH", "t_" + name,
                null, null, null, 0, 0, "READY", "admin", null, null, null), List.of());
    }

    @Test
    void filtersByFolderSubtreeAndLiftsChildrenWhenDeleted() {
        long root = datasets.createFolder("业务域", null);
        long child = datasets.createFolder("销售", root);
        long order = dataset("订单");
        long sales = dataset("销售额");
        long loose = dataset("散装数据");

        datasets.move(order, root);
        datasets.move(sales, child);

        // 不传目录 = 根目录（和数据流同口径）；all = 全部；数字 = 目录（含子目录）
        assertThat(datasets.list(null, null, null)).extracting(Dataset::id)
                .containsExactly(loose);
        assertThat(datasets.list(null, null, "root")).extracting(Dataset::id)
                .containsExactly(loose);
        assertThat(datasets.list(null, null, "all")).extracting(Dataset::id)
                .contains(order, sales, loose);
        assertThat(datasets.list(null, null, String.valueOf(root))).extracting(Dataset::id)
                .containsExactlyInAnyOrder(order, sales);
        assertThat(datasets.list(null, null, String.valueOf(child))).extracting(Dataset::id)
                .containsExactly(sales);
        assertThat(datasets.summary(repository.dataset(sales)).get("folderId")).isEqualTo(child);

        // 删除父目录：子目录和数据集都上移到根目录，数据不丢
        datasets.deleteFolder(root);
        assertThat(datasets.folders()).extracting(folder -> folder.name() + "/" + folder.parentId())
                .containsExactly("销售/null");
        assertThat(repository.dataset(order).folderId()).isNull();
        assertThat(repository.dataset(sales).folderId()).isEqualTo(child);

        datasets.delete(order);
        datasets.delete(sales);
        datasets.delete(loose);
        datasets.deleteFolder(child);
    }

    @Test
    void countsFollowTheFolderAndKeywordScope() {
        long folder = datasets.createFolder("统计", null);
        long order = dataset("订单");
        long customer = dataset("客户");
        long excel = dataset("发货", "EXCEL");
        datasets.move(customer, folder);

        // 根目录：只算未归档的两条
        assertThat(datasets.counts(null, null))
                .containsEntry("all", 2L).containsEntry("DB", 1L)
                .containsEntry("EXCEL", 1L).containsEntry("EXTRACT", 0L);
        // 目录内：只有归档进去的那条
        assertThat(datasets.counts(null, String.valueOf(folder)))
                .containsEntry("all", 1L).containsEntry("DB", 1L);
        // all：全部
        assertThat(datasets.counts(null, "all")).containsEntry("all", 3L);
        // 关键字参与统计：根目录搜「订单」只剩一条
        assertThat(datasets.counts("订单", null)).containsEntry("all", 1L);
        assertThat(datasets.counts("不存在", null)).containsEntry("all", 0L);

        datasets.delete(order);
        datasets.delete(customer);
        datasets.delete(excel);
        datasets.deleteFolder(folder);
    }

    @Test
    void rejectsBlankNamesAndUnknownFolders() {
        long id = dataset("校验");

        assertThatThrownBy(() -> datasets.createFolder("  ", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("请填写文件夹名称");
        assertThatThrownBy(() -> datasets.move(id, 999_999L))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不存在");
        assertThatThrownBy(() -> datasets.list(null, null, "999999"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不存在");

        datasets.delete(id);
    }
}
