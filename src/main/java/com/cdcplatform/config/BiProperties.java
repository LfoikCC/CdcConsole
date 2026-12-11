package com.cdcplatform.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 数据分析模块的可调参数。 */
@Component
@ConfigurationProperties(prefix = "cdc.bi")
public class BiProperties {

    /** 单张卡片一次最多取多少行。表格做了虚拟滚动，两万行在浏览器里也不卡。 */
    private int maxRows = 20000;
    /** 单条聚合查询的超时秒数：没有它，一条坏 SQL 能钉住一条源库连接几分钟。 */
    private int queryTimeoutSeconds = 30;
    /** 直连数据源建立 TCP 连接的超时秒数。主机不可达时按它快速失败，不占住请求线程。 */
    private int connectTimeoutSeconds = 5;
    /**
     * 整个看板取数的总超时秒数。卡片并行执行，但坏数据源仍可能卡到 socket 超时；
     * 到点就把还没返回的卡片标成失败，保证页面一定能渲染出来。
     */
    private int dashboardTimeoutSeconds = 20;
    /** 一个看板最多多少张卡片。 */
    private int maxCardsPerDashboard = 40;

    public int getMaxRows() {
        return maxRows;
    }

    public void setMaxRows(int maxRows) {
        this.maxRows = maxRows;
    }

    public int getQueryTimeoutSeconds() {
        return queryTimeoutSeconds;
    }

    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) {
        this.queryTimeoutSeconds = queryTimeoutSeconds;
    }

    public int getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public void setConnectTimeoutSeconds(int connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    public int getDashboardTimeoutSeconds() {
        return dashboardTimeoutSeconds;
    }

    public void setDashboardTimeoutSeconds(int dashboardTimeoutSeconds) {
        this.dashboardTimeoutSeconds = dashboardTimeoutSeconds;
    }

    public int getMaxCardsPerDashboard() {
        return maxCardsPerDashboard;
    }

    public void setMaxCardsPerDashboard(int maxCardsPerDashboard) {
        this.maxCardsPerDashboard = maxCardsPerDashboard;
    }
}
