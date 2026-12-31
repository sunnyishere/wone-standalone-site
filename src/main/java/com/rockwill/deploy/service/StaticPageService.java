package com.rockwill.deploy.service;

import cn.hutool.core.io.FileUtil;
import com.rockwill.deploy.conf.BrandConfig;
import com.rockwill.deploy.render.TemplateEnginePageRenderer;
import com.rockwill.deploy.utils.*;
import com.rockwill.deploy.vo.DomainHtmlVo;
import com.rockwill.deploy.vo.SitePage;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.util.FileSystemUtils;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import javax.annotation.PostConstruct;
import javax.net.ssl.HttpsURLConnection;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 静态页面生成服务
 * 使用TemplateEngine替代MockMvc实现页面静态化
 */
@Service
@Slf4j
public class StaticPageService {

    @Autowired
    TemplateEnginePageRenderer templateEnginePageRenderer;
    @Autowired
    RockwillKnowledgeService knowledgeService;
    @Autowired
    BrandConfig brandConfig;
    @Autowired
    ApplicationContext applicationContext;
    @Autowired
    SiteSitemapUtils siteSitemapUtils;
    @Autowired
    CloudflarePurgeService cloudflarePurgeService;

    @Autowired
    @Qualifier("jobRestTemplate")
    private RestTemplate jobRestTemplate;

    @Value("${static.output.path:${user.dir}/static-output}")
    private String staticOutputPath;

    static List<String> docFixedList = Arrays.asList("chinese-3686323", "english-3259826", "french-443636", "oldest-first-883325", "newest-first-632325");
    @Autowired
    @Qualifier("rockwillTaskExecutor")
    private ThreadPoolTaskExecutor taskExecutor;

    Map<String, Map<Integer, ConcurrentHashMap<String, SitemapGroup>>> webSitemapGroups = new ConcurrentHashMap<>();


    Map<String, List<String>> detailUrlNap = new ConcurrentHashMap<>();

    /**
     * 每轮生成的统计上下文：保存成功数、失败页面路径（页面路径 → 失败原因）
     */
    static class GenStats {
        final AtomicInteger savedCount = new AtomicInteger();
        final Map<String, String> failedPages = new ConcurrentHashMap<>();
    }

    Map<String, GenStats> genStatsMap = new ConcurrentHashMap<>();

    /**
     * 记录一次页面保存结果：成功计数或登记失败原因（用于全量结束统计遗漏）
     */
    private void recordSave(String domain, String name, boolean saved, String failReason) {
        GenStats stats = genStatsMap.get(domain);
        if (stats == null) {
            return;
        }
        if (saved) {
            stats.savedCount.incrementAndGet();
        } else {
            stats.failedPages.put(name, failReason);
        }
    }

    @Async("rockwillTaskExecutor")
    public void triggerGenPages(String domain, Map<Integer, Set<Long>> todayUpdatedIds) {
        detailUrlNap.put(domain, new CopyOnWriteArrayList<>());
        webSitemapGroups.put(domain, new ConcurrentHashMap<>());
        genStatsMap.put(domain, new GenStats());
        int state = 0;
        String reason = "";
        try {
            copyStaticResources(domain);
            generateIndexPage(domain);
            knowledgeService.getSiteMenu(domain);
            String domainPath = staticOutputPath;
            if (!domain.equals(brandConfig.getDomain())) {
                domainPath = staticOutputPath + "/" + domain;
                new File(domainPath).mkdirs();
            }
            generateMenuAndDetailPage("", domain, todayUpdatedIds);
            for (String lang : SiteMenuUtils.getLangList(domain)) {
                generateMenuAndDetailPage(lang, domain, todayUpdatedIds);
            }

            // sitemap 仅由定时全量 generateAllPages 重建：本方法（CMS 触发/增量）的 webSitemapGroups
            // 只含本轮触碰的类型，重建会覆盖完整根索引导致业务分片丢失（2026-11-10 事故根因）
            webSitemapGroups.remove(domain);
            RobotsUtils.generateRobots(domain, isHttpsSupported(domain), domainPath);
            state = 2;
        } catch (Exception e) {
            log.error("triggerGenPages exception: {}", domain, e);
            reason =e.getMessage();
            state = 3;
        }
        logGenStats(domain);
        Map<String, String> map = new HashMap<>();
        map.put("state", state + "");
        map.put("reason", reason);
        ResponseEntity<String> response = knowledgeService.submitForm("/publish/updateState", domain, map);
        log.info("主动发布更新发布状态：{},响应:{}", response.getStatusCode().value(), response.getBody());
    }

    /**
     * 生成所有静态页面
     * 生成sitemap
     * 生成robots
     *
     */
    public void generateAllPages(String domain) {
        if (ObjectUtils.isEmpty(domain)) {
            log.error("需提供独立部署域名配置: brand.domain");
            return;
        }
        detailUrlNap.put(domain, new CopyOnWriteArrayList<>());
        webSitemapGroups.put(domain, new ConcurrentHashMap<>());
        genStatsMap.put(domain, new GenStats());
        try {
            copyStaticResources(domain);
            generateIndexPage(domain);
            knowledgeService.getSiteMenu(domain);
            String domainPath = staticOutputPath;
            if (!domain.equals(brandConfig.getDomain())) {
                domainPath = staticOutputPath + "/" + domain;
                new File(domainPath).mkdirs();
            }
            generateMenuAndDetailPage("", domain, null);
            for (String lang : SiteMenuUtils.getLangList(domain)) {
                generateMenuAndDetailPage(lang, domain, null);
            }

            siteSitemapUtils.generateStaticSitemap(domain, webSitemapGroups.get(domain));
            webSitemapGroups.remove(domain);
            RobotsUtils.generateRobots(domain, isHttpsSupported(domain), domainPath);
        } catch (Exception e) {
            log.error("Failed to generating {} html files", domain, e);
        }
        logGenStats(domain);

    }

    /**
     * 更新 Contact 及各语种导航，并清理停用或改名后残留的静态页。
     */
    @Async("rockwillTaskExecutor")
    public void refreshContactPage(String domain) {
        if (!StringUtils.hasText(domain)) {
            return;
        }
        Set<String> oldNames = contactPageNames(SiteMenuUtils.getMenuPages(domain));
        oldNames.add("Contact");
        oldNames.add("contact");
        Set<String> languages = new LinkedHashSet<>(SiteMenuUtils.getLangList(domain));
        List<SitePage> menuPages = knowledgeService.getSiteMenu(domain);
        if (menuPages.isEmpty()) {
            return;
        }

        Set<String> activeNames = contactPageNames(menuPages);
        oldNames.addAll(activeNames);
        List<String> activeLanguages = SiteMenuUtils.getLangList(domain);
        languages.addAll(activeLanguages);
        languages.add("");
        Set<String> urls = new LinkedHashSet<>();
        for (String lang : languages) {
            if (lang == null || (!lang.isEmpty() && !lang.matches("[a-zA-Z0-9_-]+"))) {
                continue;
            }
            String prefix = lang.isEmpty() ? "" : "/" + lang;
            urls.add("https://" + domain + (prefix.isEmpty() ? "/" : prefix));
            for (String name : oldNames) {
                if (!activeNames.contains(name) || (!lang.isEmpty() && !activeLanguages.contains(lang))) {
                    deleteContactHtml(domain, prefixWithLang(lang, name));
                }
                urls.add("https://" + domain + prefix + "/" + name);
            }
            for (SitePage page : menuPages) {
                String slug = page.resolvePathSlug();
                if (page.getPageType() != SitePage.SitePageType.HOME && StringUtils.hasText(slug)) {
                    urls.add("https://" + domain + prefix + "/" + slug);
                }
            }
        }
        generateAllPages(domain);
        urls.add("https://" + domain + "/sitemap.xml");
        cloudflarePurgeService.purgeByUrls(domain, new ArrayList<>(urls));
    }

    private void deleteContactHtml(String domain, String pagePath) {
        Path file = Paths.get(getStaticPageFileName(domain, pagePath));
        if (!Files.isRegularFile(file)) {
            return;
        }
        // 默认地址也可能属于其他栏目，仅删除由 Contact 模板生成的文件。
        try {
            boolean contactPage;
            try (Stream<String> lines = Files.lines(file)) {
                contactPage = lines.anyMatch(line -> line.contains("<main data-contact-page"));
            }
            if (contactPage) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            log.warn("清理 Contact 静态页失败，domain={}, path={}", domain, pagePath, e);
        }
    }

    private Set<String> contactPageNames(List<SitePage> menuPages) {
        return menuPages.stream()
                .filter(page -> page.getPageType() == SitePage.SitePageType.CONTACT)
                .map(SitePage::resolvePathSlug)
                .filter(slug -> slug.matches("[a-zA-Z0-9_-]+"))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 输出一轮生成的统计：保存成功页数、失败页面明细（含原因），用于核对静态化遗漏
     */
    private void logGenStats(String domain) {
        GenStats stats = genStatsMap.remove(domain);
        if (stats == null) {
            return;
        }
        log.info("Static generation stats, site:{}, saved pages:{}, failed pages:{}",
                domain, stats.savedCount.get(), stats.failedPages.size());
        for (Map.Entry<String, String> entry : stats.failedPages.entrySet()) {
            log.info("Static generation missed page, site:{}, page:{}, reason:{}",
                    domain, entry.getKey(), entry.getValue());
        }
    }

    /**
     * 生成首页静态文件
     */
    public void generateIndexPage(String domain) {
        try {
            log.info("Start generating index  html files,site:{}", domain);
            com.rockwill.deploy.vo.DomainHtmlVo domainHtmlVo = knowledgeService.getHome(jobRestTemplate, domain);
            if (domainHtmlVo==null || ObjectUtils.isEmpty(domainHtmlVo.getHtmlContent())) {
                log.info("Failed to request index content");
                return;
            }
            saveHtml(domain, "index", domainHtmlVo.getHtmlContent());
            addWebSitemap(domainHtmlVo.getHtmlContent(), "", 1.0, domain, "", SitePage.SitePageType.HOME);
            log.info("End of generating index html files,site: {}", domain);
            String content404=templateEnginePageRenderer.renderPage("404",domainHtmlVo.getModelMap());
            saveHtml(domain, "404", content404);
        } catch (Exception e) {
            log.error("generate index html files exception，site: {}", domain, e);
        }
    }


    /**
     * 生成指定语种的首页静态文件（同步事件触发后主动回填，取数口径与全量生成的语种首页一致）
     *
     * @param domain 独立站域名
     * @param lang   语种代码（非空，如 "fr"）
     */
    public void generateLangIndexPage(String domain, String lang) {
        if (ObjectUtils.isEmpty(lang)) {
            return;
        }
        try {
            for (SitePage sitePage : SiteMenuUtils.getMenuPages(domain)) {
                if (sitePage.getPageType() != SitePage.SitePageType.HOME) {
                    continue;
                }
                String pageName = prefixWithLang(lang, sitePage.resolvePathSlug());
                DomainHtmlVo domainHtmlVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, pageName), domain);
                if (domainHtmlVo != null && !ObjectUtils.isEmpty(domainHtmlVo.getHtmlContent())) {
                    saveHtml(domain, lang, domainHtmlVo.getHtmlContent());
                } else {
                    log.warn("Failed to request lang index content, site:{}, lang:{}", domain, lang);
                }
                return;
            }
            log.warn("Home page not found in menu data, skip lang index generation, site:{}, lang:{}", domain, lang);
        } catch (Exception e) {
            log.error("generate lang index html files exception, site:{}, lang:{}", domain, lang, e);
        }
    }

    /**
     * 菜单及详情页面
     */
    public void generateMenuAndDetailPage(String lang, String domain, Map<Integer, Set<Long>> updatedIdsByType) {
        log.info("Start generating menu  html files,site:{},lang:{}", domain, lang);
        long start=System.currentTimeMillis();
        if (ObjectUtils.isEmpty(SiteMenuUtils.getMenuPages(domain))) {
            log.error("Failed to request menu data: {}", domain);
            return;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (SitePage sitePage : SiteMenuUtils.getMenuPages(domain)) {
            if (sitePage.getPageType() == SitePage.SitePageType.HOME
                    && ObjectUtils.isEmpty(lang)) {
                continue;
            }
            boolean delta = isIncrementalDetailType(sitePage.getPageType(),updatedIdsByType);
            Set<Long> validIdSet = getUpdatedIdsByPageType(sitePage.getPageType(), updatedIdsByType);
            if (delta && validIdSet.isEmpty()){
                log.info("No updated ids for pageType:{}, skip list and detail generation, domain:{}, lang:{}",
                        sitePage.getPageType(), domain, lang);
                continue;
            }
            String pageName = prefixWithLang(lang, sitePage.resolvePathSlug());
            String menuPath = getApiPath(domain, pageName);
            DomainHtmlVo domainHtmlVo = knowledgeService.getFromApi(jobRestTemplate, menuPath, domain);
            if (domainHtmlVo != null &&  domainHtmlVo.getHttpErrCode()==404){
                deleteSavedHtml(domain, pageName);
            }
            if (domainHtmlVo == null || ObjectUtils.isEmpty(domainHtmlVo.getHtmlContent())) {
                recordSave(domain, pageName, false, domainHtmlVo == null
                        ? "menu api returned null" : "menu api returned empty content");
            }
            if (domainHtmlVo != null && !ObjectUtils.isEmpty(domainHtmlVo.getHtmlContent())) {
                saveHtml(domain, pageName, domainHtmlVo.getHtmlContent());
                if (sitePage.getPageType() == SitePage.SitePageType.HOME) {
                    //其他语种首页：sitemap 只登记语言根路径，避免出现 "/Home" 条目
                    saveHtml(domain, lang, domainHtmlVo.getHtmlContent());
                    addWebSitemap(domainHtmlVo.getHtmlContent(), "/" + lang, 1.0, domain, lang, SitePage.SitePageType.HOME);
                    continue;
                }
                addWebSitemap(domainHtmlVo.getHtmlContent(), "/" + pageName,
                        getPriorityByPageType(sitePage.getPageType().intValue()), domain, lang, sitePage.getPageType().intValue());
                if (sitePage.getPageType() == SitePage.SitePageType.CONTACT) {
                    continue;
                }
                List<CompletableFuture<Void>> pageTaskList = processPagination(sitePage, null, domainHtmlVo, false, lang, domain, updatedIdsByType);
                if (!pageTaskList.isEmpty()) {
                    futures.addAll(pageTaskList);
                }
                if (sitePage.getPageType() == SitePage.SitePageType.PRODUCTS
                        || sitePage.getPageType() == SitePage.SitePageType.DOCUMENTS) {
                    CompletableFuture<Void> menuTask = CompletableFuture.runAsync(() -> {
                        processMenuCategory(sitePage, domainHtmlVo, lang, domain);
                    }, taskExecutor);
                    futures.add(menuTask);
                }
                if (sitePage.getPageType() != SitePage.SitePageType.PROFILE) {
                    List<CompletableFuture<Void>> detailTasks = processDetailPages(sitePage, domainHtmlVo, lang, domain, updatedIdsByType);
                    if (!detailTasks.isEmpty()) {
                        futures.addAll(detailTasks);
                    }
                }
            }
        }
        CompletableFuture<Void> allFutures = CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
        try {
            allFutures.join();
        } catch (Exception e) {
            log.error("waiting menu and detail result exception", e);
        }

        log.info("End of generating  menu html files,site: {},lang:{},cost time:{}", domain, lang,(System.currentTimeMillis()-start)/1000);
    }

    private List<CompletableFuture<Void>> processPagination(SitePage sitePage, SitePage catePage, DomainHtmlVo domainHtmlVo, boolean isSubMenu, String lang, String domain, Map<Integer, Set<Long>> updatedIdsByType) {
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        if (domainHtmlVo.getTotalPages() != null && domainHtmlVo.getTotalPages() > 1) {
            for (int p = 1; p <= domainHtmlVo.getTotalPages(); p++) {
                String menuName = sitePage.resolvePathSlug() + "-" + p;
                if (catePage != null) {
                    // catePage.pageName 已是库 slug 段（可含历史 id），不再拼 cateId
                    menuName = sitePage.resolvePathSlug() + "/" + catePage.getPageName() + "-" + p;
                }
                if (!ObjectUtils.isEmpty(lang)) {
                    menuName = lang + "/" + menuName;
                }
                DomainHtmlVo menuPageVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, menuName), domain);
                if (menuPageVo!=null && menuPageVo.getHttpErrCode()==404){
                    deleteSavedHtml(domain, menuName);
                }
                if (menuPageVo == null || ObjectUtils.isEmpty(menuPageVo.getHtmlContent())) {
                    recordSave(domain, menuName, false, menuPageVo == null
                            ? "pagination api returned null" : "pagination api returned empty content");
                }
                if (menuPageVo!=null && !ObjectUtils.isEmpty(menuPageVo.getHtmlContent())){
                    saveHtml(domain, menuName, menuPageVo.getHtmlContent());

                    //仅对菜单根列表页面进行处理详情采集
                    if (p >= 2 && !isSubMenu) {
                        if (sitePage.getPageType() != SitePage.SitePageType.PROFILE) {
                            List<CompletableFuture<Void>> detailTasks = processDetailPages(sitePage, menuPageVo, lang, domain, updatedIdsByType);
                            if (!detailTasks.isEmpty()) {
                                futures.addAll(detailTasks);
                            }
                        }
                    }
                }
            }
        }
        return futures;
    }


    /**
     * 生成页面菜单涉及到分类的页面
     *
     * @param sitePage     页面类型
     * @param domainHtmlVo 包含渲染后的html数据对象
     */
    public void processMenuCategory(SitePage sitePage, DomainHtmlVo domainHtmlVo, String lang, String domain) {
        log.info("Start generating menu category  html files,menu:{},lang:{}", sitePage.getPageName(), lang);
        // 分类
        if (domainHtmlVo.getModelMap() != null) {
            List<LinkedHashMap<String, Object>> categories = (List<LinkedHashMap<String, Object>>) domainHtmlVo.getModelMap().get("association");
            int pageType = sitePage.getPageType() == null ? 0 : sitePage.getPageType().intValue();
            for (LinkedHashMap<String, Object> category : categories) {
                SitePage cate = new SitePage();
                cate.setPageName(resolveMenuCategoryPageSegment(pageType, category));
                cate.setId(Long.parseLong(category.get("id").toString()));
                processSubCategory(sitePage, cate, lang, domain);
                if (category.containsKey("children")) {
                    List<LinkedHashMap<String, Object>> childs = (List<LinkedHashMap<String, Object>>) category.get("children");
                    if (!childs.isEmpty()) {
                        for (LinkedHashMap<String, Object> child : childs) {
                            SitePage sub = new SitePage();
                            sub.setPageName(resolveMenuCategoryPageSegment(pageType, child));
                            sub.setId(Long.parseLong(child.get("id").toString()));
                            processSubCategory(sitePage, sub, lang, domain);
                        }
                    }
                }
            }
        }

        if (sitePage.getPageType() == SitePage.SitePageType.DOCUMENTS) {
            //资料 语言及排序分类页
            for (String sort : docFixedList) {
                String docName = sitePage.resolvePathSlug() + "/" + sort;
                if (!ObjectUtils.isEmpty(lang)) {
                    docName = lang + "/" + docName;
                }
                DomainHtmlVo subVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, docName), domain);
                saveHtml(domain, docName, subVo.getHtmlContent());
                addWebSitemap(subVo.getHtmlContent(), "/" + docName, 1.0, domain, lang, SitePage.SitePageType.DOCUMENTS);
                SitePage sub = new SitePage();
                sub.setPageName(sort);
                List<CompletableFuture<Void>> futures= processPagination(sitePage, sub, subVo, true, lang, domain, null);
            }
        }
        log.info("End of generating menu category html files,menu: {}", sitePage.getPageName());
    }

    /**
     * 菜单分类静态化路径段：库 slugUrl 优先。
     * Products → 空则 normalizeString（对齐 resolveCategorySlugUrl）；
     * Documents → 空则 generateSmartSlug（对齐 resolveSlugUrl / 资料分类 04）。
     */
    String resolveMenuCategoryPageSegment(int pageType, Map<String, Object> category) {
        if (category == null) {
            return "";
        }
        Object slugUrl = category.get("slugUrl");
        Object name = category.get("name");
        String slugStr = slugUrl == null ? null : slugUrl.toString();
        String nameStr = name == null ? null : name.toString();
        if (pageType == SitePage.SitePageType.DOCUMENTS) {
            return ThymeleafUtils.resolveSlugUrl(slugStr, nameStr);
        }
        return ThymeleafUtils.resolveCategorySlugUrl(slugStr, nameStr);
    }

    private List<CompletableFuture<Void>>  processSubCategory(SitePage menu, SitePage sitePage, String lang, String domain) {
        // sitePage.pageName 已是分类库 slug 段，不再拼 id
        String docName = menu.resolvePathSlug() + "/" + sitePage.getPageName();
        if (!ObjectUtils.isEmpty(lang)) {
            docName = lang + "/" + docName;
        }
        DomainHtmlVo categoryVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, docName), domain);
        if (categoryVo==null){
            recordSave(domain, docName, false, "category api returned null");
            return new ArrayList<>();
        }
        if (categoryVo.getHttpErrCode() == 404){
            deleteSavedHtml(domain, docName);
            return new ArrayList<>();
        }
        if (ObjectUtils.isEmpty(categoryVo.getHtmlContent())){
            recordSave(domain, docName, false, "category api returned empty content");
            return new ArrayList<>();
        }
        saveHtml(domain, docName, categoryVo.getHtmlContent());
        addWebSitemap(categoryVo.getHtmlContent(), "/" + docName, getPriorityByPageType(menu.getPageType().intValue()), domain, lang, menu.getPageType().intValue());
        List<CompletableFuture<Void>> futures = processPagination(menu, sitePage, categoryVo, true, lang, domain, null);
        return futures;
    }

    public List<CompletableFuture<Void>> processDetailPages(SitePage sitePage, DomainHtmlVo domainHtmlVo, String lang, String domain, Map<Integer, Set<Long>> updatedIdsByType) {
        log.info("Start generating details html files,detail:{}", sitePage.getPageName());
        List<CompletableFuture<Void>> futureList = new ArrayList<>();
        String cssQuery = getDetailCssQuery(sitePage.getPageType());
        if (ObjectUtils.isEmpty(cssQuery)) {
            log.error("Currently, only products, documents, news, solutions, Blog, and Success Reference are supported for static details.");
            return new ArrayList<>();
        }
        boolean incrementalEnabled = isIncrementalDetailType(sitePage.getPageType(), updatedIdsByType);
        Set<Long> validIdSet = getUpdatedIdsByPageType(sitePage.getPageType(), updatedIdsByType);
        // 增量命中：用本页 rows 里更新 id 的库 slug 对齐详情链；不再只靠 URL 含 "-业务id"（纯段会漏刷）
        Set<String> deltaSlugSegments = incrementalEnabled
                ? collectDeltaSlugSegments(domainHtmlVo, validIdSet) : Collections.emptySet();
        List<String> detailUrlList = getDetailLinkFromPage(domainHtmlVo.getHtmlContent(), cssQuery);
        for (String detailUrl : detailUrlList) {
            boolean isDeltaId = !incrementalEnabled
                    || isIncrementalDetailHit(detailUrl, validIdSet, deltaSlugSegments);
            if ((incrementalEnabled && !isDeltaId) || detailUrlNap.get(domain).contains(detailUrl)) {
                continue;
            }
            detailUrlNap.get(domain).add(detailUrl);
            CompletableFuture<Void> detailTask = CompletableFuture.runAsync(() -> {
                DomainHtmlVo subVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, detailUrl), domain);
                if (subVo == null || ObjectUtils.isEmpty(subVo.getHtmlContent())) {
                    recordSave(domain, detailUrl, false, subVo == null
                            ? "detail api returned null" : "detail api returned empty content");
                }
                saveHtml(domain, detailUrl, subVo == null ? "" : subVo.getHtmlContent());
                if (subVo != null) {
                    int pageType = sitePage.getPageType().intValue();
                    addWebSitemap(subVo.getHtmlContent(), "/" + detailUrl, getPriorityByPageType(pageType),
                            domain, lang, pageType, subVo.getDetailUpdated());
                    // 型号链接（-series{id}）不再全量静态化，改由 /page/** 路由按需渲染
                        /*
                        if (detailUrl.contains(sitePage.getPageName() + "/detail")) {
                            if (subVo.getModelMap() != null && subVo.getModelMap().containsKey("modelList")) {
                                List<LinkedHashMap<String, Object>> modelList = (List<LinkedHashMap<String, Object>>) subVo.getModelMap().get("modelList");
                                for (LinkedHashMap<String, Object> model : modelList) {
                                    String modelName = sitePage.getPageName() + subVo.getModelMap().get("suffix").toString().replace("/detail", "") + "-series" + model.get("id");
                                    if (!ObjectUtils.isEmpty(lang)) {
                                        modelName = lang + "/" + modelName;
                                    }
                                    DomainHtmlVo modelVo = knowledgeService.getFromApi(jobRestTemplate, getApiPath(domain, modelName), domain);
                                    saveHtml(domain, modelName, modelVo.getHtmlContent());
                                }
                            }
                        }
                        */
                }
            }, taskExecutor);
            futureList.add(detailTask);
        }
        log.info("End of generating details html files,detail: {}", sitePage.getPageName());
        return futureList;
    }

    String getDetailCssQuery(Long pageType) {
        if (pageType == null) {
            return "";
        }
        String cssQuery = "";
        if (pageType == SitePage.SitePageType.DOCUMENTS) {
            cssQuery = "a.library-detail-link";
        } else if (pageType == 3 || pageType == 5 || pageType == 7 || pageType == 8) {
            cssQuery = "a.inline-a-link";
        } else if (pageType == 2) {
            cssQuery = "li.dd-hover4 > a";
        }
        return cssQuery;
    }

    private boolean isIncrementalDetailType(Long pageType, Map<Integer, Set<Long>> updatedIdsByType) {
        if (updatedIdsByType == null || updatedIdsByType.isEmpty() || pageType == null) {
            return false;
        }
        int type = pageType.intValue();
        return type == SitePage.SitePageType.PRODUCTS
                || type == SitePage.SitePageType.SOLUTIONS
                || type == SitePage.SitePageType.NEWS
                || type == SitePage.SitePageType.SUCCESS_REFERENCE
                || type == SitePage.SitePageType.BLOG
                || type == SitePage.SitePageType.DOCUMENTS;
    }

    private Set<Long> getUpdatedIdsByPageType(Long pageType, Map<Integer, Set<Long>> updatedIdsByType) {
        if (updatedIdsByType == null || pageType == null) {
            return Collections.emptySet();
        }
        Set<Long> ids = updatedIdsByType.get(pageType.intValue());
        return ids == null ? Collections.emptySet() : ids;
    }

    /**
     * 从当前列表页 model.pageData.rows 收集「本次更新 id」对应的库 slug 段（与出链 resolveSlugUrl 同口径）。
     */
    @SuppressWarnings("unchecked")
    Set<String> collectDeltaSlugSegments(DomainHtmlVo domainHtmlVo, Set<Long> validIdSet) {
        Set<String> slugs = new HashSet<>();
        if (domainHtmlVo == null || domainHtmlVo.getModelMap() == null
                || validIdSet == null || validIdSet.isEmpty()) {
            return slugs;
        }
        Object pageDataObj = domainHtmlVo.getModelMap().get("pageData");
        if (!(pageDataObj instanceof Map)) {
            return slugs;
        }
        Object rowsObj = ((Map<?, ?>) pageDataObj).get("rows");
        if (!(rowsObj instanceof List)) {
            return slugs;
        }
        for (Object rowObj : (List<?>) rowsObj) {
            if (!(rowObj instanceof Map)) {
                continue;
            }
            Map<String, Object> row = (Map<String, Object>) rowObj;
            Long id = toLongId(row.get("id"));
            if (id == null || !validIdSet.contains(id)) {
                continue;
            }
            String slugFromDb = row.get("slugUrl") == null ? null : String.valueOf(row.get("slugUrl"));
            String title = firstNonBlank(
                    row.get("pName"), row.get("name"), row.get("title"), row.get("i18nName"), row.get("i18nTitle"));
            String slug = ThymeleafUtils.resolveSlugUrl(slugFromDb, title);
            if (StringUtils.hasText(slug)) {
                slugs.add(slug.trim());
            }
        }
        return slugs;
    }

    /**
     * 增量是否刷该详情链：末段等于库 slug，或（兼容老段）URL 仍含 "-业务id"。
     */
    private boolean isIncrementalDetailHit(String detailUrl, Set<Long> validIdSet, Set<String> deltaSlugSegments) {
        if (!StringUtils.hasText(detailUrl)) {
            return false;
        }
        String leaf = detailUrl;
        int slash = detailUrl.lastIndexOf('/');
        if (slash >= 0 && slash < detailUrl.length() - 1) {
            leaf = detailUrl.substring(slash + 1);
        }
        int query = leaf.indexOf('?');
        if (query >= 0) {
            leaf = leaf.substring(0, query);
        }
        if (deltaSlugSegments != null) {
            for (String slug : deltaSlugSegments) {
                if (StringUtils.hasText(slug) && leaf.equals(slug)) {
                    return true;
                }
            }
        }
        if (validIdSet != null) {
            for (Long id : validIdSet) {
                if (id != null && leaf.endsWith("-" + id)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Long toLongId(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String firstNonBlank(Object... values) {
        if (values == null) {
            return null;
        }
        for (Object value : values) {
            if (value == null) {
                continue;
            }
            String s = String.valueOf(value).trim();
            if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) {
                return s;
            }
        }
        return null;
    }

    List<String> getDetailLinkFromPage(String htmlContent, String cssQuery) {
        try {
            Document document = Jsoup.parse(htmlContent);
            Elements directChildLinks = document.select(cssQuery);
            return directChildLinks.stream().map(element -> element.attr("href"))
                    .filter(s -> s.startsWith("/")).map(link -> link.substring(1)).collect(Collectors.toList());
        } catch (Exception e) {
            log.error("getDetailLinkFromPage exception", e);
        }
        return new ArrayList<>();

    }

    public void deleteSavedHtml(String domain, String namePrefix) {
        String menuPagePath = getStaticPageFileName(domain, namePrefix);
        FileUtil.del(new File(menuPagePath));
    }

    public void saveHtml(String domain, String namePrefix, String html) {
        if (ObjectUtils.isEmpty(html)) {
            log.info("Empty html content,uri:{}", namePrefix);
            recordSave(domain, namePrefix, false, "empty html content");
            return;
        }
        String menuPagePath = getStaticPageFileName(domain, namePrefix);
        try {
            templateEnginePageRenderer.saveToFile(html, menuPagePath);
            recordSave(domain, namePrefix, true, null);
        } catch (IOException e) {
            log.error("save {} html file exception", namePrefix, e);
            recordSave(domain, namePrefix, false, "save file exception: " + e.getMessage());
        }
    }

    String getStaticPageFileName(String domain, String namePrefix) {
        String fileName = sanitizeFileName(namePrefix) + ".html";
        String baseStaticPath = staticOutputPath;
        if (!domain.equals(brandConfig.getDomain())) {
            baseStaticPath += "/" + domain;
        }
        String siteDir = new File(baseStaticPath).getAbsolutePath();
        if (!"index.html".equals(fileName)) {
            if (namePrefix.equals("404")){
                fileName = "404.html";
            }else{
                String baseName = fileName.replace(".html", "");
                siteDir = new File(siteDir, baseName).getAbsolutePath();
                fileName = "index.html";
            }
        }
        return new File(siteDir, fileName).getAbsolutePath();
    }


    private String getApiPath(String domain, String name) {
        if (!name.startsWith("/")) {
            name = "/" + name;
        }
        return PathMatchUtils.matchResult(name, domain).getForwardTarget();
    }

    /** 按现有页面路由获取同步更新所需的最新 HTML。 */
    DomainHtmlVo loadRefreshPage(String domain, String path) {
        if (path.isEmpty()) {
            return knowledgeService.getHome(jobRestTemplate, domain);
        }
        PathMatchUtils.MatchResult route = PathMatchUtils.matchResult("/" + path, domain);
        if (route.getForwardTarget() == null || route.isRedirect() || Boolean.TRUE.equals(route.getIllegal())) {
            log.warn("Skip unsupported static refresh path, domain:{}, path:{}", domain, path);
            return null;
        }
        return knowledgeService.getFromApi(jobRestTemplate, route.getForwardTarget(), domain);
    }

    /** 按 CMS 转发目标拉页（如 public/detail?menuName=Products&id=123），供同步按业务 id 兜底。 */
    DomainHtmlVo loadRefreshByApi(String domain, String forwardTarget) {
        if (!StringUtils.hasText(forwardTarget)) {
            return null;
        }
        return knowledgeService.getFromApi(jobRestTemplate, forwardTarget, domain);
    }

    /**
     * 复制静态资源文件到输出目录
     */
    public void copyStaticResources(String domain) throws IOException {
        log.info("Start copying static resource files");
        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        try {
            Resource[] resources = resolver.getResources("classpath:/static/**/*");
            if (resources.length == 0) {
                log.error("No static resource files were found under classpath:/static/");
                return;
            }
            for (Resource resource : resources) {
                if (!resource.exists() || !resource.isReadable()) {
                    continue;
                }

                try {
                    String resourcePath = getRelativeResourcePath(resource);
                    if (resourcePath == null) {
                        continue;
                    }
                    String target = staticOutputPath;
//                    if (!domain.equals(brandConfig.getDomain())) {
//                        target += "/" + domain;
//                    }
                    Path targetFile = Paths.get(target + "/static", resourcePath);
                    Files.createDirectories(targetFile.getParent());

                    // 特殊处理robots.txt和sitemap文件，复制到根目录
                    String filename = targetFile.getFileName().toString();
                    if ("robots.txt".equals(filename) || filename.startsWith("sitemap")) {
                        Path rootTarget = Paths.get(staticOutputPath,
                                domain.equals(brandConfig.getDomain()) ? "" : domain,
                                filename);
                        copyResourceToFile(resource, rootTarget);
                    } else {
                        copyResourceToFile(resource, targetFile);
                    }
                } catch (Exception e) {
                    log.error("An error occurred while copying resources: {}", resource.getDescription(), e);
                }
            }
            log.info("Static resource file copying completed");

        } catch (IOException e) {
            log.error("An IO exception occurred while searching for static resources.", e);
            throw e;
        }
    }

    /**
     * 从Resource对象中提取相对于classpath:/static/的路径
     */
    private String getRelativeResourcePath(Resource resource) throws IOException {
        String resourceDescription = resource.getURI().toString();
        if (resourceDescription.contains("!/")) {
            String pathAfterStatic = resourceDescription.substring(resourceDescription.indexOf("/static/") + 8);
            return java.net.URLDecoder.decode(pathAfterStatic, "UTF-8");
        } else {
            int staticIndex = resourceDescription.indexOf("/static/");
            if (staticIndex != -1) {
                return resourceDescription.substring(staticIndex + 8);
            }
        }

        log.error("Unable to resolve relative path to resource: {}", resourceDescription);
        return null;
    }

    /**
     * 将Resource资源复制到指定的目标文件
     */
    private void copyResourceToFile(Resource resource, Path targetFile) throws IOException {
        try (InputStream inputStream = resource.getInputStream();
             OutputStream outputStream = Files.newOutputStream(targetFile)) {
            StreamUtils.copy(inputStream, outputStream);
        }
    }

    private String sanitizeFileName(String fileName) {
        return fileName.replaceAll("\\s", "-").replaceAll("[\\\\:*?\"<>|]", "");
    }

    /**
     * 根据页面类型返回 sitemap 优先级
     */
    private double getPriorityByPageType(int pageType) {
        if (pageType == SitePage.SitePageType.HOME
                || pageType == SitePage.SitePageType.SOLUTIONS
                || pageType == SitePage.SitePageType.BLOG
                || pageType == SitePage.SitePageType.SUCCESS_REFERENCE) {
            return 1.0;
        } else if (pageType == SitePage.SitePageType.PRODUCTS) {
            return 0.9;
        }
        return 0.6;
    }


    private boolean isHttpsSupported(String domain) {
        try {
            String httpsUrl = "https://" + domain;
            URL url = new URL(httpsUrl);
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            connection.setRequestMethod("HEAD");
            connection.addRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Safari/537.36");
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            int responseCode = connection.getResponseCode();
            connection.disconnect();
            return responseCode >= 200 && responseCode < 400;
        } catch (Exception e) {
            return false;
        }
    }

    static String prefixWithLang(String lang, String path) {
        if (ObjectUtils.isEmpty(path) || ObjectUtils.isEmpty(lang)) {
            return path;
        }
        return lang + "/" + path;
    }

    private void addWebSitemap(String html, String uri, double priority, String domain, String lang, int pageType) {
        addWebSitemap(html, uri, priority, domain, lang, pageType, new Date());
    }

    private void addWebSitemap(String html, String uri, double priority, String domain, String lang, int pageType,
                               Date lastMod) {
        if (ObjectUtils.isEmpty(html)) {
            return;
        }
        uri = sanitizeFileName(uri);
        String uriBase = extractUriBase(uri, lang);
        boolean isDefault = ObjectUtils.isEmpty(lang);

        Map<Integer, ConcurrentHashMap<String, SitemapGroup>> typeGroups =
                webSitemapGroups.computeIfAbsent(domain, k -> new ConcurrentHashMap<>());
        ConcurrentHashMap<String, SitemapGroup> groups =
                typeGroups.computeIfAbsent(pageType, k -> new ConcurrentHashMap<>());

        SitemapGroup.LangEntry entry = new SitemapGroup.LangEntry(uri, lang, priority, isDefault);
        groups.compute(uriBase, (key, group) -> {
            if (group == null) {
                group = new SitemapGroup(uriBase, pageType);
                group.setLastMod(lastMod);
            } else if (lastMod != null && (group.getLastMod() == null || lastMod.after(group.getLastMod()))) {
                group.setLastMod(lastMod);
            }
            group.getLangEntries().put(lang, entry);
            return group;
        });
    }

    /**
     * 从完整 URI 中提取不含语言前缀的 base URI
     */
    private String extractUriBase(String uri, String lang) {
        if (ObjectUtils.isEmpty(lang) || ObjectUtils.isEmpty(uri)) {
            return uri;
        }
        String langPrefix = "/" + lang;
        if (uri.equals(langPrefix)) {
            return "";
        }
        if (uri.startsWith(langPrefix + "/")) {
            return uri.substring(langPrefix.length());
        }
        return uri;
    }

}
