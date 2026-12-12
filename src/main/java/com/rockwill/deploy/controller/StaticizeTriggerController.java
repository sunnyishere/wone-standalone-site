package com.rockwill.deploy.controller;

import cn.hutool.core.io.FileUtil;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.rockwill.deploy.conf.BrandConfig;
import com.rockwill.deploy.service.CloudflarePurgeService;
import com.rockwill.deploy.service.StaticPageRefreshService;
import com.rockwill.deploy.service.StaticPageService;
import com.rockwill.deploy.utils.SiteMenuUtils;
import com.rockwill.deploy.utils.SyncRequestRateLimiter;
import com.rockwill.deploy.vo.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import javax.annotation.Resource;
import java.io.File;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 静态化触发入口。
 * 既负责常规静态页生成，也负责站点同步事件触发后的本地文件删除与 Cloudflare 缓存清理。
 */
@RestController
@Slf4j
@RequestMapping("/api/staticize")
public class StaticizeTriggerController {

    private static final Pattern DOCUMENT_CATEGORY_DIRECTORY = Pattern.compile(".+?-(\\d+)(?:-\\d+)?");
    private final SyncRequestRateLimiter syncRequestRateLimiter = new SyncRequestRateLimiter();

    @Autowired
    StaticPageService staticPageService;

    @Resource
    BrandConfig brandConfig;

    @Autowired
    CloudflarePurgeService cloudflarePurgeService;

    @Autowired
    StaticPageRefreshService staticPageRefreshService;


    /**
     * 手动触发静态化生成。
     * 支持全站生成，也支持按产品、文章、案例、新闻等指定 ID 增量生成。
     */
    @PostMapping("/trigger")
    public ResponseEntity<String> triggerStaticization(@ModelAttribute SecurityReq request) {
        log.info("Received publish : {}", request.getData());
        String domain = "";
        Map<Integer, Set<Long>> resultMap = new HashMap<>();
        if (JSON.isValid(request.getData().toString())) {
            JSONObject object = JSON.parseObject(request.getData().toString());
            domain = object.getString("domain");
            if (StringUtils.hasText(object.getString("prodIds"))) {
                resultMap.put(SitePage.SitePageType.PRODUCTS, Arrays.stream(object.getString("prodIds")
                        .split(",")).filter(StringUtils::hasText).map(Long::parseLong).collect(Collectors.toSet()));
            }
            if (StringUtils.hasText(object.getString("articleIds"))) {
                resultMap.put(SitePage.SitePageType.SOLUTIONS, Arrays.stream(object.getString("articleIds")
                        .split(",")).filter(StringUtils::hasText).map(Long::parseLong).collect(Collectors.toSet()));
            }
            if (StringUtils.hasText(object.getString("caseIds"))) {
                resultMap.put(SitePage.SitePageType.SUCCESS_REFERENCE, Arrays.stream(object.getString("caseIds")
                        .split(",")).filter(StringUtils::hasText).map(Long::parseLong).collect(Collectors.toSet()));
            }
            if (StringUtils.hasText(object.getString("newsIds"))) {
                resultMap.put(SitePage.SitePageType.NEWS, Arrays.stream(object.getString("newsIds")
                        .split(",")).filter(StringUtils::hasText).map(Long::parseLong).collect(Collectors.toSet()));
            }
        } else {
            domain = request.getData().toString();
        }
        staticPageService.triggerGenPages(domain, resultMap);
        return ResponseEntity.ok("Static page generated accepted");
    }

    /**
     * 处理独立站同步事件。
     * 栏目新增或更新提交后台重建，其他事件按各自的静态化规则处理。
     */
    @PostMapping("/sync")
    public ResponseEntity<String> triggerSync(@ModelAttribute SecurityReq request,
                                              @RequestAttribute(name = "parsedData", required = false) JSONObject parsedData) {
        if (parsedData != null) {
            StandaloneSyncEvent standaloneSyncEvent = JSON.parseObject(parsedData.toString(), StandaloneSyncEvent.class);
            if (standaloneSyncEvent.getAction() == StandaloneSyncAction.DELETE) {
                log.warn("ignore delete event: {}", standaloneSyncEvent);
                return ResponseEntity.ok("Static page generated accepted");
            }
            boolean contactPage = standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.PAGE
                    && Long.valueOf(SitePage.SitePageType.CONTACT).equals(standaloneSyncEvent.getEntityId());
            boolean singleLanguageRefresh = !contactPage && StaticPageRefreshService.supports(standaloneSyncEvent);
            String language = singleLanguageRefresh
                    ? StaticPageRefreshService.normalizeLanguage(standaloneSyncEvent.getLang()) : null;
            long retryAfter = syncRequestRateLimiter.acquire(standaloneSyncEvent, language);
            if (retryAfter > 0) {
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter))
                        .body("Sync rate limit reached for this entity");
            }
            log.info("trigger sync: {}", parsedData);
            if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.SITE) {
                staticPageService.triggerGenPages(standaloneSyncEvent.getDeployDomain(), Collections.emptyMap());
                return ResponseEntity.ok("Full site generation accepted");
            }
            if (contactPage) {
                staticPageService.refreshContactPage(standaloneSyncEvent.getDeployDomain());
                return ResponseEntity.ok("Contact page refresh accepted");
            }
            if (singleLanguageRefresh) {
                staticPageRefreshService.refresh(standaloneSyncEvent);
                return ResponseEntity.ok("success");
            }
            SyncContext syncContext = buildSyncContext(standaloneSyncEvent);
            if (syncContext == null) {
                return ResponseEntity.ok("Static page generated accepted");
            }
            Set<String> urlSet = new LinkedHashSet<>();

            /**
             *  PAGE即更新菜单时，仅需要更新列表及分类页即可
             */
//            if (standaloneSyncEvent.getEntityType() != StandaloneSyncEntityType.PAGE
//                    || standaloneSyncEvent.getEntityId() == SitePage.SitePageType.HOME) {
                collectHomePage(syncContext, standaloneSyncEvent, urlSet);
//            }
                collectPaginationPages(syncContext, standaloneSyncEvent, urlSet);
                collectMainPages(syncContext, standaloneSyncEvent, urlSet);
                collectLangPages(syncContext, standaloneSyncEvent, urlSet);
                cloudflarePurgeService.purgeByUrls(standaloneSyncEvent.getDeployDomain(), new ArrayList<>(urlSet));
        }
        return ResponseEntity.ok("success");
    }

    /**
     * 根据同步事件构建当前页面类型的上下文信息，便于后续统一查找和删除静态文件。
     */
    private SyncContext buildSyncContext(StandaloneSyncEvent standaloneSyncEvent) {
        StandaloneSyncEntityType entityType = standaloneSyncEvent.getEntityType();
        for (SitePage sitePage : SiteMenuUtils.getMenuPages(standaloneSyncEvent.getDeployDomain())) {
            if (entityType.getPageType() == sitePage.getPageType().intValue()
                    || (entityType.getPageType() == 0 && sitePage.getPageType().equals(standaloneSyncEvent.getEntityId()))) {
                String pageName = sitePage.resolvePathSlug();
                String domainPrefix = standaloneSyncEvent.getDeployDomain().equals(brandConfig.getDomain())
                        ? ""
                        : "/" + standaloneSyncEvent.getDeployDomain();
                File rootPath = new File(brandConfig.getStaticOutput() + domainPrefix);
                File pagePath = new File(rootPath, pageName);
                return new SyncContext(
                        pageName,
                        sitePage.getPageType() == SitePage.SitePageType.PRODUCTS,
                        rootPath,
                        pagePath,
                        ""
                );
            }
        }
        return null;
    }

    /**
     * 收集站点首页文件。
     * 首页引用栏目内容，刷新时保留现有文件并覆盖写入，同时清理首页缓存。
     */
    private void collectHomePage(SyncContext syncContext,
                                 StandaloneSyncEvent standaloneSyncEvent,
                                 Set<String> urlSet) {
        if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.DOCUMENT_CATEGORY) {
            return;
        }
        String homeUrlPath = syncContext.urlPrefix.isEmpty() ? "/" : syncContext.urlPrefix;
        recordUrl(standaloneSyncEvent.getDeployDomain(), homeUrlPath, urlSet);
        if (syncContext.urlPrefix.isEmpty()) {
            staticPageService.generateIndexPage(standaloneSyncEvent.getDeployDomain());
        } else {
            staticPageService.generateLangIndexPage(standaloneSyncEvent.getDeployDomain(),
                    syncContext.urlPrefix.substring(1));
        }
    }

    /**
     * 收集当前栏目下的分页目录。
     * 同步后分页内容可能整体失效，因此这里按栏目统一删除并记录待 purge URL。
     */
    private void collectPaginationPages(SyncContext syncContext,
                                        StandaloneSyncEvent standaloneSyncEvent,
                                        Set<String> urlSet) {
        if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.DOCUMENT_CATEGORY
                || !syncContext.rootPath.exists()) {
            return;
        }
        File[] paginationDirs = syncContext.rootPath.listFiles(pathname -> pathname.isDirectory()
                && pathname.getName().startsWith(syncContext.pageName + "-"));
        if (paginationDirs == null) {
            return;
        }
        for (File file : paginationDirs) {
            deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                    syncContext.urlPrefix + "/" + file.getName(), urlSet);
        }
    }

    /**
     * 收集当前栏目下的主页面和详情目录。
     * 非产品类按实体 ID 匹配目录；产品类额外处理系列页和 detail 目录。
     */
    private void collectMainPages(SyncContext syncContext,
                                  StandaloneSyncEvent standaloneSyncEvent,
                                  Set<String> urlSet) {
        File[] files = syncContext.pagePath.listFiles();
        if (files == null) {
            return;
        }
        boolean documentCategory = standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.DOCUMENT_CATEGORY;
        for (File file : files) {
            if (documentCategory) {
                Matcher matcher = DOCUMENT_CATEGORY_DIRECTORY.matcher(file.getName());
                if (file.isDirectory() && matcher.matches()
                        && matcher.group(1).equals(String.valueOf(standaloneSyncEvent.getEntityId()))) {
                    deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                            syncContext.urlPrefix + "/" + syncContext.pageName + "/" + file.getName(), urlSet);
                }
                continue;
            }
            if (isIndexFile(file)) {
                if (new File(syncContext.rootPath, "index.html").equals(file)) {
                    continue;
                }
                deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                        syncContext.urlPrefix + "/" + syncContext.pageName, urlSet);
                continue;
            }
            if (!file.isDirectory()) {
                continue;
            }
            if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.PAGE) {
                continue;
            }
            if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.DOCUMENTS
                    && "detail".equals(file.getName())) {
                collectDetailPages(file, syncContext, standaloneSyncEvent, urlSet);
                continue;
            }
            if (standaloneSyncEvent.getEntityType() == StandaloneSyncEntityType.CATEGORY) {
                // 分类目录匹配 {name}-{id}(-{p}) 形态，默认语言与各语种目录均按此规则失效。
                // 分类名称/排序也影响侧栏，因此同时失效其他分类页及其分页。
                if (file.getName().matches(".+-\\d+(-\\d+)?")) {
                    deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                            syncContext.urlPrefix + "/" + syncContext.pageName + "/" + file.getName(), urlSet);
                }
                continue;
            }
            if (syncContext.isProd) {
                collectProductPages(file, syncContext, standaloneSyncEvent, urlSet);
            } else if (file.getName().contains("-" + standaloneSyncEvent.getEntityId())) {
                deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                        syncContext.urlPrefix + "/" + syncContext.pageName + "/" + file.getName(), urlSet);
            }
        }
    }

    /**
     * 处理产品类页面的删除规则。
     * 包括系列页、detail 详情页以及普通产品目录页。
     */
    private void collectProductPages(File file,
                                     SyncContext syncContext,
                                     StandaloneSyncEvent standaloneSyncEvent,
                                     Set<String> urlSet) {
        String fileName = file.getName();
        Long entityId = standaloneSyncEvent.getEntityId();
        if (fileName.contains("-" + entityId + "-series")) {
            deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                    syncContext.urlPrefix + "/" + syncContext.pageName + "/" + fileName, urlSet);
            return;
        }
        if ("detail".equals(fileName)) {
            collectDetailPages(file, syncContext, standaloneSyncEvent, urlSet);
            return;
        }
        if (!fileName.contains("series")) {
            deleteAndRecord(file, standaloneSyncEvent.getDeployDomain(),
                    syncContext.urlPrefix + "/" + syncContext.pageName + "/" + fileName, urlSet);
        }
    }

    /**
     * 删除 detail 子目录中与同步实体 ID 对应的静态详情页。
     */
    private void collectDetailPages(File detailDirectory,
                                    SyncContext syncContext,
                                    StandaloneSyncEvent standaloneSyncEvent,
                                    Set<String> urlSet) {
        File[] detailFiles = detailDirectory.listFiles(
                pathname -> pathname.getName().contains("-" + standaloneSyncEvent.getEntityId()));
        if (detailFiles == null) {
            return;
        }
        for (File detailFile : detailFiles) {
            deleteAndRecord(detailFile, standaloneSyncEvent.getDeployDomain(),
                    syncContext.urlPrefix + "/" + syncContext.pageName + "/detail/" + detailFile.getName(), urlSet);
        }
    }

    private boolean isIndexFile(File file) {
        return file.isFile() && "index.html".equals(file.getName());
    }

    /**
     * 收集其他语种目录下与当前同步事件对应的静态文件。
     * 语种列表来自 SiteMenuUtils（getMenu 响应），各语种页面位于 {语种}/ 目录下，
     * 目录结构与默认语言一致，复用默认语言的收集逻辑逐语种删除并记录待 purge URL。
     *
     * @param syncContext         默认语言的页面上下文
     * @param standaloneSyncEvent 同步事件
     * @param urlSet              待提交 Cloudflare 的 URL 集合
     */
    private void collectLangPages(SyncContext syncContext,
                                  StandaloneSyncEvent standaloneSyncEvent,
                                  Set<String> urlSet) {
        for (String lang : SiteMenuUtils.getLangList(standaloneSyncEvent.getDeployDomain())) {
            if (!StringUtils.hasText(lang)) {
                continue;
            }
            File langRootPath = new File(syncContext.rootPath, lang);
            if (!langRootPath.exists()) {
                continue;
            }
            SyncContext langContext = new SyncContext(syncContext.pageName, syncContext.isProd,
                    langRootPath, new File(langRootPath, syncContext.pageName), "/" + lang);
            collectHomePage(langContext, standaloneSyncEvent, urlSet);
            collectPaginationPages(langContext, standaloneSyncEvent, urlSet);
            collectMainPages(langContext, standaloneSyncEvent, urlSet);
        }
    }

    /**
     * 删除本地静态文件或目录，并记录需要提交到 Cloudflare 的完整 URL。
     * 若传入域名不包含协议头，默认补全为 https。
     */
    private void deleteAndRecord(File file, String domain, String path, Set<String> urlSet) {
        if (file.exists()) {
            FileUtil.del(file);
            recordUrl(domain, path, urlSet);
        }
    }

    private void recordUrl(String domain, String path, Set<String> urlSet) {
        String normalizedDomain = domain.startsWith("http://") || domain.startsWith("https://")
                ? domain
                : "https://" + domain;
        urlSet.add(normalizedDomain + path);
    }

    /**
     * 同步处理过程中使用的页面上下文。
     * 封装栏目名称、是否产品页、本地静态目录位置以及 URL 前缀（默认语言为空串，语种为 "/{lang}"）。
     */
    private static class SyncContext {
        private final String pageName;
        private final boolean isProd;
        private final File rootPath;
        private final File pagePath;
        /** 记录待 purge URL 时使用的路径前缀：默认语言为 ""，语种目录为 "/{lang}" */
        private final String urlPrefix;

        private SyncContext(String pageName, boolean isProd, File rootPath, File pagePath, String urlPrefix) {
            this.pageName = pageName;
            this.isProd = isProd;
            this.rootPath = rootPath;
            this.pagePath = pagePath;
            this.urlPrefix = urlPrefix;
        }
    }
}
