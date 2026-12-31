package com.rockwill.deploy.service;

import com.rockwill.deploy.utils.SiteMenuUtils;
import com.rockwill.deploy.utils.ThymeleafUtils;
import com.rockwill.deploy.vo.DomainHtmlVo;
import com.rockwill.deploy.vo.SitePage;
import com.rockwill.deploy.vo.StandaloneSyncAction;
import com.rockwill.deploy.vo.StandaloneSyncEntityType;
import com.rockwill.deploy.vo.StandaloneSyncEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 按事件重新生成指定语种的静态页面，发布后清理对应的 CDN 缓存。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class StaticPageRefreshService {
    private static final Pattern DOMAIN = Pattern.compile("[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*");
    private static final Pattern MENU = Pattern.compile("[a-zA-Z0-9_%\\-]+");
    private static final Pattern LANGUAGE = Pattern.compile("[a-zA-Z]{2,3}(?:_[a-zA-Z]{2})?");
    private static final Pattern LEGACY_CATEGORY = Pattern.compile(".+-(\\d+)");
    private static final Pattern PRODUCT_SERIES = Pattern.compile("(.+)-series\\d+");
    private static final int NOT_FOUND = 404;

    private final StaticPageService staticPages;
    private final RockwillKnowledgeService knowledgeService;
    private final CloudflarePurgeService cloudflare;
    private final ConcurrentMap<String, Object> domainLocks = new ConcurrentHashMap<>();

    /** 判断事件是否属于栏目新增或更新流程。 */
    public static boolean supports(StandaloneSyncEvent event) {
        StandaloneSyncAction action = event.getAction();
        return (action == StandaloneSyncAction.CREATE || action == StandaloneSyncAction.UPDATE)
                && targetPageType(event) != null;
    }

    private static Long targetPageType(StandaloneSyncEvent event) {
        StandaloneSyncEntityType type = event.getEntityType();
        if (type == null || type == StandaloneSyncEntityType.SITE) {
            return null;
        }
        if (type != StandaloneSyncEntityType.PAGE) {
            return (long) type.getPageType();
        }
        Long id = event.getEntityId();
        return id != null && id >= SitePage.SitePageType.HOME && id <= SitePage.SitePageType.BLOG ? id : null;
    }

    /** 串行发布同一域名的栏目更新，避免同步任务互相覆盖文件或穿插清缓存。 */
    @Async("rockwillTaskExecutor")
    public void refresh(StandaloneSyncEvent event) {
        String domain = event.getDeployDomain();
        Long pageType = targetPageType(event);
        if (pageType == null || domain == null || !DOMAIN.matcher(domain).matches()
                || event.getEntityId() == null || event.getEntityId() <= 0) {
            log.warn("Skip static refresh for incomplete event, eventId:{}", event.getEventId());
            return;
        }
        synchronized (domainLocks.computeIfAbsent(domain, key -> new Object())) {
            refreshDomain(event, pageType);
        }
    }

    private void refreshDomain(StandaloneSyncEvent event, Long pageType) {
        String domain = event.getDeployDomain();
        SitePage previousMenu = findMenu(SiteMenuUtils.getMenuPages(domain), pageType);
        SitePage menu = findMenu(knowledgeService.getSiteMenu(domain), pageType);
        if (menu == null) {
            log.warn("No matching CMS menu for static refresh, domain:{}, pageType:{}", domain, pageType);
            return;
        }
        boolean refreshAllDocumentLanguages = event.getEntityType() == StandaloneSyncEntityType.DOCUMENT_CATEGORY
                && event.getLang() == null;
        String lang = resolveLanguage(event);
        if (lang == null) {
            log.warn("Skip static refresh for unsupported language, domain:{}, eventId:{}", domain, event.getEventId());
            return;
        }
        Set<String> purgeUrls = new LinkedHashSet<>();
        Set<String> languages = new LinkedHashSet<>();
        languages.add(lang);
        if (refreshAllDocumentLanguages) {
            SiteMenuUtils.getLangList(domain).stream()
                    .filter(language -> language != null && LANGUAGE.matcher(language).matches())
                    .forEach(languages::add);
        }
        for (String language : languages) {
            try {
                MenuRefresh refresh = new MenuRefresh(event, menu, language, purgeUrls);
                if (refreshAllDocumentLanguages) {
                    refresh.refreshDocumentCategory();
                } else {
                    refresh.run(previousMenu);
                }
            } catch (RuntimeException e) {
                log.error("Static refresh failed, domain:{}, pageType:{}, lang:{}", domain, pageType, language, e);
            }
        }
        if (!purgeUrls.isEmpty()) {
            cloudflare.purgeByUrls(domain, new ArrayList<>(purgeUrls));
        }
    }

    private String resolveLanguage(StandaloneSyncEvent event) {
        String lang = normalizeLanguage(event.getLang());
        if (lang == null || lang.isEmpty()) {
            return lang;
        }
        return SiteMenuUtils.getLangList(event.getDeployDomain()).contains(lang) ? lang : null;
    }

    /** 转为静态目录语种，默认英文返回空串，格式无效返回 null。 */
    public static String normalizeLanguage(String locale) {
        if (locale == null) {
            return "";
        }
        if (!LANGUAGE.matcher(locale).matches()) {
            return null;
        }
        String lang = locale.split("_", 2)[0].toLowerCase(Locale.ROOT);
        return "en".equals(lang) ? "" : lang;
    }

    private SitePage findMenu(List<SitePage> menus, Long pageType) {
        return menus.stream()
                .filter(page -> pageType.equals(page.getPageType()) && MENU.matcher(page.resolvePathSlug()).matches())
                .findFirst().orElse(null);
    }

    private final class MenuRefresh {
        private final String domain;
        private final String lang;
        private final String menuPath;
        private final StandaloneSyncEntityType type;
        private final Long entityId;
        private final int pageType;
        private final Set<String> purgeUrls;
        private final Set<String> updatedDetails = new LinkedHashSet<>();
        private final Set<String> categorySlugs = new LinkedHashSet<>();

        private MenuRefresh(StandaloneSyncEvent event, SitePage menu, String lang, Set<String> purgeUrls) {
            this.domain = event.getDeployDomain();
            this.lang = lang;
            this.menuPath = StaticPageService.prefixWithLang(lang, menu.resolvePathSlug());
            this.type = event.getEntityType();
            this.entityId = event.getEntityId();
            this.pageType = menu.getPageType().intValue();
            this.purgeUrls = purgeUrls;
        }

        private void run(SitePage previousMenu) {
            if (type == StandaloneSyncEntityType.DOCUMENT_CATEGORY) {
                refreshCategories(staticPages.loadRefreshPage(domain, menuPath));
                return;
            }

            // 对应语种的首页也可能引用该栏目。
            DomainHtmlVo home = staticPages.loadRefreshPage(domain, lang);
            if (hasHtml(home)) {
                publish(lang, home);
            }
            if (pageType == SitePage.SitePageType.HOME) {
                return;
            }
            if (type == StandaloneSyncEntityType.PAGE && previousMenu != null) {
                String oldMenuPath = StaticPageService.prefixWithLang(lang, previousMenu.resolvePathSlug());
                if (!staticFile(menuPath).equals(staticFile(oldMenuPath))) {
                    retireListing(oldMenuPath);
                }
            }
            DomainHtmlVo menuPage = refreshListing(menuPath);
            if (hasHtml(menuPage) && (pageType == SitePage.SitePageType.PRODUCTS
                    || pageType == SitePage.SitePageType.DOCUMENTS) && type != StandaloneSyncEntityType.PAGE) {
                refreshCategories(menuPage);
            }
            if (type != StandaloneSyncEntityType.PAGE && type != StandaloneSyncEntityType.CATEGORY) {
                refreshDetails();
            }
        }

        private DomainHtmlVo refreshListing(String path) {
            retireListing(path);
            DomainHtmlVo page = staticPages.loadRefreshPage(domain, path);
            publish(path, page);
            if (!hasHtml(page)) {
                return page;
            }
            collectDetailLinks(page);
            Integer totalPages = page.getTotalPages();
            if (totalPages == null && pageType != SitePage.SitePageType.PROFILE) {
                return page;
            }
            int lastPage = totalPages != null && totalPages > 1 ? totalPages : 0;
            for (int number = 1; number <= lastPage; number++) {
                String paginationPath = path + "-" + number;
                if (isCategoryPath(paginationPath)) {
                    continue;
                }
                purgeUrls.add(url(paginationPath));
                DomainHtmlVo pagination = staticPages.loadRefreshPage(domain, paginationPath);
                publish(paginationPath, pagination);
                if (hasHtml(pagination)) {
                    collectDetailLinks(pagination);
                }
            }
            return page;
        }

        private void refreshDocumentCategory() {
            DomainHtmlVo menuPage = staticPages.loadRefreshPage(domain, menuPath);
            if (!hasHtml(menuPage)) {
                return;
            }
            if (menuPage.getModelMap() == null) {
                refreshCategories(menuPage);
                return;
            }

            Map<String, String> visibleCategories = new LinkedHashMap<>();
            readCategories(menuPage.getModelMap().get("association"), visibleCategories);
            Map<String, String> hiddenCategories = new LinkedHashMap<>();
            readCategories(menuPage.getModelMap().get("hiddenDocumentCategories"), hiddenCategories);
            categorySlugs.addAll(visibleCategories.values());
            categorySlugs.addAll(hiddenCategories.values());
            categorySlugs.addAll(StaticPageService.docFixedList);

            String categoryId = entityId.toString();
            Set<String> oldSegments = readStaticCategories().getOrDefault(categoryId, Collections.emptySet());
            String hiddenSegment = hiddenCategories.get(categoryId);
            if (hiddenSegment == null && !visibleCategories.containsKey(categoryId)) {
                // CMS 可能只返回部分分类，沿用旧 URL 回查。
                oldSegments.forEach(segment -> refreshListing(menuPath + "/" + segment));
            } else {
                oldSegments.forEach(segment -> retireListing(menuPath + "/" + segment));
                if (hiddenSegment != null) {
                    retireListing(menuPath + "/" + hiddenSegment);
                }
            }

            // 资料分类筛选会渲染在栏目、其他分类及固定筛选页中。
            retireListing(menuPath);
            publish(menuPath, menuPage);
            visibleCategories.forEach((id, segment) -> {
                String path = menuPath + "/" + segment;
                if (categoryId.equals(id)) {
                    refreshListing(path);
                } else {
                    retireListing(path);
                }
            });
            StaticPageService.docFixedList.forEach(segment -> retireListing(menuPath + "/" + segment));
        }

        private void refreshCategories(DomainHtmlVo menuPage) {
            Map<String, String> categories = new LinkedHashMap<>();
            if (hasHtml(menuPage) && menuPage.getModelMap() != null) {
                readCategories(menuPage.getModelMap().get("association"), categories);
            }
            String categoryId = entityId.toString();
            categorySlugs.addAll(categories.values());
            if (pageType == SitePage.SitePageType.DOCUMENTS) {
                categorySlugs.addAll(StaticPageService.docFixedList);
            }
            Map<String, Set<String>> oldSegments = readStaticCategories();
            if (type == StandaloneSyncEntityType.DOCUMENT_CATEGORY && !categories.containsKey(categoryId)) {
                // CMS 有时只在导航中返回部分分类。已静态化的分类仍可用原有 URL 回查。
                Set<String> existing = oldSegments.get(categoryId);
                if (existing != null) {
                    existing.forEach(segment -> refreshListing(menuPath + "/" + segment));
                }
                return;
            }
            categories.forEach((id, segment) -> {
                if (type != StandaloneSyncEntityType.DOCUMENT_CATEGORY || categoryId.equals(id)) {
                    String path = menuPath + "/" + segment;
                    if (oldSegments.containsKey(id)) {
                        oldSegments.get(id).stream()
                                .filter(old -> !staticFile(path).equals(staticFile(menuPath + "/" + old)))
                                .forEach(old -> retireListing(menuPath + "/" + old));
                    }
                    refreshListing(path);
                }
            });
            if (type == StandaloneSyncEntityType.DOCUMENTS && hasHtml(menuPage) && menuPage.getModelMap() != null) {
                StaticPageService.docFixedList.stream().filter(segment -> !categories.containsValue(segment))
                        .forEach(segment -> refreshListing(menuPath + "/" + segment));
            }
        }

        @SuppressWarnings("unchecked")
        private void readCategories(Object value, Map<String, String> categories) {
            if (!(value instanceof List)) {
                return;
            }
            for (Object item : (List<?>) value) {
                if (item instanceof Map) {
                    Map<String, Object> category = (Map<String, Object>) item;
                    String id = Objects.toString(category.get("id"), "");
                    String slug = staticPages.resolveMenuCategoryPageSegment(pageType, category);
                    if (id.matches("\\d+") && isSlug(slug)) {
                        categories.put(id, slug);
                    }
                    readCategories(category.get("children"), categories);
                }
            }
        }

        private Map<String, Set<String>> readStaticCategories() {
            Map<String, Set<String>> categories = new LinkedHashMap<>();
            Path menuDirectory = staticFile(menuPath).getParent();
            Set<String> existing = staticChildren(menuDirectory);
            for (String name : existing) {
                Matcher matcher = LEGACY_CATEGORY.matcher(name);
                if (categorySlugs.contains(name) || !matcher.matches()) {
                    continue;
                }
                String base = name.substring(0, matcher.start(1) - 1);
                // 分页依附于已知分类目录，分类 slug 本身也可能以多段数字结尾。
                if (!existing.contains(base) && !categorySlugs.contains(base)) {
                    categories.computeIfAbsent(matcher.group(1), key -> new LinkedHashSet<>()).add(name);
                }
            }
            return categories;
        }

        private boolean isCategoryPath(String path) {
            return path.startsWith(menuPath + "/") && categorySlugs.contains(detailSlug(path));
        }

        private void collectDetailLinks(DomainHtmlVo page) {
            if (type == StandaloneSyncEntityType.PAGE || type == StandaloneSyncEntityType.CATEGORY
                    || type == StandaloneSyncEntityType.DOCUMENT_CATEGORY) {
                return;
            }
            // 列表行里用 id 对上的库 slug 直接拼详情路径（纯段不依赖 HTML 链 / 目录名带 -id）
            Set<String> slugs = staticPages.collectDeltaSlugSegments(page, Collections.singleton(entityId));
            for (String slug : slugs) {
                if (!isSlug(slug)) {
                    continue;
                }
                updatedDetails.add(usesFlatDetails()
                        ? menuPath + "/" + slug
                        : menuPath + "/detail/" + slug);
            }
            // 兼容：行里暂时拿不到 slug 时，仍从列表 HTML 链里捞带 -id 的老路径
            if (!slugs.isEmpty()) {
                return;
            }
            staticPages.getDetailLinkFromPage(page.getHtmlContent(), staticPages.getDetailCssQuery((long) pageType))
                    .stream().map(path -> path.split("[?#]", 2)[0])
                    .filter(this::isDetailPath)
                    .filter(path -> hasLegacyId(detailSlug(path)))
                    .forEach(updatedDetails::add);
        }

        private boolean isDetailPath(String path) {
            String prefix = menuPath + "/";
            if (!path.startsWith(prefix) || path.contains("\\")) {
                return false;
            }
            String segment = path.substring(prefix.length());
            if (segment.startsWith("detail/")) {
                return isSlug(segment.substring("detail/".length()));
            }
            return usesFlatDetails() && isSlug(segment);
        }

        private boolean hasLegacyId(String slug) {
            return slug.endsWith("-" + entityId);
        }

        private String detailSlug(String path) {
            return path.substring(path.lastIndexOf('/') + 1);
        }

        private boolean isSlug(String segment) {
            return StringUtils.hasText(segment) && segment.indexOf('/') == -1 && segment.indexOf('\\') == -1
                    && !segment.equals(".") && !segment.equals("..");
        }

        private boolean usesFlatDetails() {
            return pageType != SitePage.SitePageType.PRODUCTS && pageType != SitePage.SitePageType.DOCUMENTS;
        }

        private void refreshDetails() {
            Set<String> oldDetails = new LinkedHashSet<>();
            Path menuDirectory = staticFile(menuPath).getParent();
            staticChildren(menuDirectory.resolve("detail")).stream().map(name -> menuPath + "/detail/" + name)
                    .filter(path -> hasLegacyId(detailSlug(path))).forEach(oldDetails::add);
            if (usesFlatDetails()) {
                staticChildren(menuDirectory).stream().map(name -> menuPath + "/" + name)
                        .filter(path -> hasLegacyId(detailSlug(path))).forEach(oldDetails::add);
            }
            // 列表未命中且磁盘也无 *-id 时（产品纯段常见）：按业务 id 直查 CMS 拿 slug 再覆盖
            if (updatedDetails.isEmpty() && oldDetails.isEmpty()) {
                if (publishDetailByEntityId()) {
                    refreshProductSeries(menuDirectory, updatedDetails);
                    return;
                }
                log.warn("No detail path resolved for static refresh, domain:{}, menu:{}, entityId:{}, lang:{}",
                        domain, menuPath, entityId, lang);
                return;
            }
            // 有库 slug 只发纯段；旧 *-id 只删不重发（CMS 已按纯段解析，再请求 *-id 易 404）
            Set<String> targetDetails = updatedDetails.isEmpty() ? oldDetails : updatedDetails;
            oldDetails.forEach(this::retire);
            targetDetails.stream().filter(path -> !oldDetails.contains(path)).forEach(this::retire);
            targetDetails.forEach(path -> publish(path, staticPages.loadRefreshPage(domain, path)));
            refreshProductSeries(menuDirectory, targetDetails);
        }

        private void refreshProductSeries(Path menuDirectory, Set<String> targetDetails) {
            if (pageType != SitePage.SitePageType.PRODUCTS || targetDetails == null || targetDetails.isEmpty()) {
                return;
            }
            Set<String> productSlugs = new LinkedHashSet<>();
            targetDetails.forEach(path -> productSlugs.add(detailSlug(path)));
            staticChildren(menuDirectory).stream()
                    .filter(name -> {
                        Matcher series = PRODUCT_SERIES.matcher(name);
                        return series.matches() && (productSlugs.contains(series.group(1)) || hasLegacyId(series.group(1)));
                    })
                    .map(name -> menuPath + "/" + name)
                    .forEach(path -> {
                        retire(path);
                        publish(path, staticPages.loadRefreshPage(domain, path));
                    });
        }

        /**
         * 产品/资料：列表扫不到 id、本地又无 *-id 目录时，用 public/detail?id= 直查，
         * 从返回模型取 slug 写到 detail/{slug}（或资料同口径）。
         */
        private boolean publishDetailByEntityId() {
            if (pageType != SitePage.SitePageType.PRODUCTS && pageType != SitePage.SitePageType.DOCUMENTS) {
                return false;
            }
            String menuSlug = lang.isEmpty() ? menuPath : menuPath.substring(lang.length() + 1);
            StringBuilder api = new StringBuilder("public/detail?menuName=").append(menuSlug)
                    .append("&id=").append(entityId);
            if (!lang.isEmpty()) {
                api.append("&lang=").append(lang);
            }
            DomainHtmlVo page = staticPages.loadRefreshByApi(domain, api.toString());
            if (!hasHtml(page)) {
                log.warn("CMS detail-by-id returned empty HTML, domain:{}, menu:{}, entityId:{}, lang:{}",
                        domain, menuSlug, entityId, lang);
                return false;
            }
            String slug = extractSlugFromDetailModel(page);
            if (!isSlug(slug)) {
                log.warn("CMS detail-by-id missing usable slug, domain:{}, menu:{}, entityId:{}, lang:{}",
                        domain, menuSlug, entityId, lang);
                return false;
            }
            String path = menuPath + "/detail/" + slug;
            updatedDetails.add(path);
            publish(path, page);
            log.info("Static refresh detail-by-id hit, domain:{}, path:{}, entityId:{}", domain, path, entityId);
            return true;
        }

        @SuppressWarnings("unchecked")
        private String extractSlugFromDetailModel(DomainHtmlVo page) {
            if (page == null || page.getModelMap() == null) {
                return null;
            }
            Map<String, Object> model = page.getModelMap();
            Object bean = pageType == SitePage.SitePageType.DOCUMENTS
                    ? firstNonNull(model.get("library"), model.get("document"), model.get("prod"))
                    : firstNonNull(model.get("prod"), model.get("library"));
            String slugFromDb = null;
            String title = null;
            if (bean instanceof Map) {
                Map<String, Object> map = (Map<String, Object>) bean;
                slugFromDb = map.get("slugUrl") == null ? null : String.valueOf(map.get("slugUrl"));
                title = firstNonBlankText(map.get("pName"), map.get("name"), map.get("title"));
            }
            if (!StringUtils.hasText(slugFromDb) && model.get("slugUrl") != null) {
                slugFromDb = String.valueOf(model.get("slugUrl"));
            }
            return ThymeleafUtils.resolveSlugUrl(slugFromDb, title);
        }

        private Object firstNonNull(Object... values) {
            if (values == null) {
                return null;
            }
            for (Object value : values) {
                if (value != null) {
                    return value;
                }
            }
            return null;
        }

        private String firstNonBlankText(Object... values) {
            if (values == null) {
                return null;
            }
            for (Object value : values) {
                if (value == null) {
                    continue;
                }
                String text = String.valueOf(value).trim();
                if (!text.isEmpty() && !"null".equalsIgnoreCase(text)) {
                    return text;
                }
            }
            return null;
        }

        private void publish(String path, DomainHtmlVo page) {
            if (!hasHtml(page)) {
                log.warn("CMS did not return usable HTML for static refresh, domain:{}, path:{}", domain, path);
                return;
            }
            Path target = staticFile(path);
            try {
                Files.createDirectories(target.getParent());
                Path staging = Files.createTempDirectory(target.getParent(), ".static-refresh-");
                Path temporary = staging.resolve("index.html");
                try {
                    Files.write(temporary, page.getHtmlContent().getBytes(StandardCharsets.UTF_8));
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(temporary);
                    Files.deleteIfExists(staging);
                }
                purgeUrls.add(url(path));
            } catch (IOException e) {
                log.error("Failed to publish refreshed static page, domain:{}, path:{}", domain, path, e);
            }
        }

        private void retireListing(String path) {
            retire(path);
            Path directory = staticFile(path).getParent();
            Pattern currentPages = Pattern.compile(Pattern.quote(directory.getFileName().toString()) + "-\\d{1,10}");
            int lastSlash = path.lastIndexOf('/');
            for (String name : staticChildren(directory.getParent())) {
                String paginationPath = path.substring(0, lastSlash + 1) + name;
                if (currentPages.matcher(name).matches() && !isCategoryPath(paginationPath)) {
                    retire(paginationPath);
                }
            }
        }

        private void retire(String path) {
            Path target = staticFile(path);
            if (target.equals(staticFile(lang))) {
                return;
            }
            try {
                Files.deleteIfExists(target);
                // 即使源站没有文件，CDN 也可能缓存了曾经的回源响应。
                purgeUrls.add(url(path));
            } catch (IOException e) {
                log.error("Failed to retire outdated static page, domain:{}, path:{}", domain, path, e);
            }
        }

        private Path staticFile(String path) {
            return Paths.get(staticPages.getStaticPageFileName(domain, path.isEmpty() ? "index" : path));
        }

        private String url(String path) {
            return "https://" + domain + "/" + path;
        }

        private Set<String> staticChildren(Path parent) {
            Set<String> names = new LinkedHashSet<>();
            if (Files.isDirectory(parent)) {
                try (DirectoryStream<Path> children = Files.newDirectoryStream(parent)) {
                    for (Path child : children) {
                        if (Files.isRegularFile(child.resolve("index.html"))) {
                            names.add(child.getFileName().toString());
                        }
                    }
                } catch (IOException e) {
                    log.error("Failed to inspect existing static pages, domain:{}, directory:{}", domain, parent, e);
                }
            }
            return names;
        }
    }

    private static boolean hasHtml(DomainHtmlVo page) {
        return page != null && page.getHttpErrCode() != NOT_FOUND && StringUtils.hasText(page.getHtmlContent());
    }
}
