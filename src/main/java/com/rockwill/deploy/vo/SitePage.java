package com.rockwill.deploy.vo;

import java.io.Serializable;
import java.util.Date;
import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Data;

/**
 * 页面管理对象 site_page
 *
 * @author ruoyi
 * @date 2025-06-09
 */
@Data
public class SitePage implements Serializable {
    private static final long serialVersionUID = 1L;

    /** 主键，自增ID */
    private Long id;

    /** 1=Home, 2=Products, 3=Solutions, 4=Documents, 5=News, 6=Profile */
    private Long pageType;

    /** 页面名称（可自定义修改） */
    private String pageName;

    /** 菜单页网址段（对外路径；可与 pageName 不一致） */
    private String slugUrl;

    /** 页面名称多语种译文（getMenu 接口按当前语种返回，导航/面包屑显示用） */
    private String i18nName;

    /** 页面标题多语种译文（列表/卡片标题显示用） */
    private String i18nTitle;

    /** 简短描述文字（用于卡片/摘要显示） */
    private String description;

    /** 详细内容 */
    private String detailedText;

    /** seo标题 */
    private String seoTitle;

    /** seo的内容 */
    private String seoContent;

    /** seo的关键字 */
    private String seoKeywords;

    /** 创建时间 */
    @JsonFormat(pattern = "yyyy-MM-dd")
    private Date created;

    /** 用户id */
    private Long uid;

    /** 字体颜色 */
    private String fontColor;

    /** 头部颜色 */
    private String headColor;

    /** 头部字体颜色 */
    private String headFontColor;

    /** 排序 */
    private Long sort;

    /** 是否显示 0不显示 1显示 */
    private Long isShow;

    /** 背景图 */
    private String icon;

    /** Mobile banner image. */
    private String h5ImgUrl;


    public static  class SitePageType{
        public static final int HOME=1;
        public static final int PRODUCTS=2;
        public static final int SOLUTIONS=3;
        public static final int DOCUMENTS=4;
        public static final int NEWS=5;
        public static final int PROFILE=6;
        public static final int SUCCESS_REFERENCE=7;
        public static final int BLOG=8;
        public static final int CONTACT=9;
    }

    /** 菜单网址段：只认 slugUrl */
    public String resolvePathSlug() {
        return slugUrl == null ? "" : slugUrl.trim();
    }

}
