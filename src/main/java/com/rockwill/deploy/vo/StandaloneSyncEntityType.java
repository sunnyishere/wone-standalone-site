package com.rockwill.deploy.vo;

import lombok.Getter;

@Getter
public enum StandaloneSyncEntityType {
    PRODUCT(SitePage.SitePageType.PRODUCTS),
    CATEGORY(SitePage.SitePageType.PRODUCTS), // 默认语言的产品分类更新
    SOLUTION(SitePage.SitePageType.SOLUTIONS),
    DOCUMENTS(SitePage.SitePageType.DOCUMENTS),
    NEWS(SitePage.SitePageType.NEWS),
    BLOG(SitePage.SitePageType.BLOG),
    PAGE(0), //菜单sitePage更新
    SITE(-1), //全站公共配置更新
    SUCCESS_CASE(SitePage.SitePageType.SUCCESS_REFERENCE),
    DOCUMENT_CATEGORY(SitePage.SitePageType.DOCUMENTS);

    final int pageType;

    StandaloneSyncEntityType(int pageType) {
        this.pageType = pageType;
    }

}
