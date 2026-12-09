package com.rockwill.deploy.service;

import com.rockwill.deploy.conf.LegacyRedirectProperties;
import com.rockwill.deploy.utils.SiteMenuUtils;
import com.rockwill.deploy.vo.SitePage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 历史 404 链接兜底 301 服务（仅处理「产品 / 资料」两类菜单）。
 * <p>
 * 菜单段以当前站 {@link SitePage#resolvePathSlug()} 为准（可与显示名不一致）；
 * 请求首段命中该栏 slug 或仍等于其 pageName（改段前旧链）时才兜底。
 * 301 目标一律写当前 slug，避免写死 Products / Documents。
 */
@Service
@Slf4j
public class LegacyRedirectService {

    private static final Pattern LANG_PREFIX = Pattern.compile("^/([a-z]{2}(?:-[A-Za-z]{2})?)(?=/)");

    @Autowired
    private LegacyRedirectProperties properties;

    /**
     * 解析历史 404 请求的 301 目标。
     *
     * @param host 归一后的请求域名（PathMatchingInterceptor resolvedHost 口径）
     * @param uri  原始请求 URI（含语种前缀与查询串）
     * @return 301 目标绝对地址；无法推断时返回 null
     */
    public String resolveRedirect(String host, String uri) {
        if (!properties.resolveEnabled() || host == null || uri == null) {
            return null;
        }
        SitePage productsPage = findMenuByPageType(host, SitePage.SitePageType.PRODUCTS);
        SitePage documentsPage = findMenuByPageType(host, SitePage.SitePageType.DOCUMENTS);
        String productsSlug = pathSlugOrNull(productsPage);
        String documentsSlug = pathSlugOrNull(documentsPage);
        if (!StringUtils.hasText(productsSlug) && !StringUtils.hasText(documentsSlug)) {
            return null;
        }

        ParsedRequest parsed = parse(uri, productsPage, documentsPage);
        if (parsed == null) {
            return null;
        }
        if (parsed.documents) {
            return buildDocumentsDetail(host, parsed, documentsSlug);
        }
        if (parsed.products) {
            return buildProductsList(host, parsed, productsSlug);
        }
        return null;
    }

    private String buildDocumentsDetail(String host, ParsedRequest parsed, String documentsSlug) {
        if (!StringUtils.hasText(documentsSlug)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(schemePrefix(host));
        if (parsed.lang != null && !parsed.lang.isEmpty()) {
            sb.append('/').append(parsed.lang);
        }
        sb.append('/').append(documentsSlug).append("/detail/").append(parsed.lastSegment);
        return sb.toString();
    }

    private String buildProductsList(String host, ParsedRequest parsed, String productsSlug) {
        if (!StringUtils.hasText(productsSlug)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(schemePrefix(host));
        if (parsed.lang != null && !parsed.lang.isEmpty()) {
            sb.append('/').append(parsed.lang);
        }
        sb.append('/').append(productsSlug);
        return sb.toString();
    }

    /**
     * 解析历史 404 URI：剥离语种前缀，按当前站产品/资料菜单段识别。
     * 资料仅处理「菜单段/{slug}」缺 detail/；产品处理「菜单段/**」多段；菜单根页本身不兜底。
     */
    private ParsedRequest parse(String uri, SitePage productsPage, SitePage documentsPage) {
        String path = uri;
        int queryIndex = path.indexOf('?');
        if (queryIndex >= 0) {
            path = path.substring(0, queryIndex);
        }
        String lang = null;
        Matcher lm = LANG_PREFIX.matcher(path);
        if (lm.find()) {
            lang = lm.group(1);
            path = path.substring(lm.end());
        }
        if (path.endsWith("/") || path.contains("//") || path.length() < 2) {
            return null;
        }
        String[] segments = path.substring(1).split("/");
        if (segments.length < 2) {
            return null;
        }
        String menuName = segments[0];
        boolean documents = matchesMenuSegment(menuName, documentsPage);
        boolean products = matchesMenuSegment(menuName, productsPage);
        if (!documents && !products) {
            return null;
        }
        if (documents && (segments.length != 2 || "detail".equalsIgnoreCase(segments[1]))) {
            return null;
        }
        ParsedRequest parsed = new ParsedRequest();
        parsed.lang = lang;
        parsed.menuName = menuName;
        parsed.lastSegment = segments[segments.length - 1];
        parsed.documents = documents;
        parsed.products = products;
        return parsed;
    }

    /** 命中当前 slug，或改段前仍用 pageName 当段的旧链 */
    private boolean matchesMenuSegment(String segment, SitePage page) {
        if (page == null || !StringUtils.hasText(segment)) {
            return false;
        }
        String slug = pathSlugOrNull(page);
        if (StringUtils.hasText(slug) && slug.equalsIgnoreCase(segment)) {
            return true;
        }
        String pageName = page.getPageName();
        return StringUtils.hasText(pageName) && pageName.equalsIgnoreCase(segment);
    }

    private SitePage findMenuByPageType(String host, int pageType) {
        for (SitePage page : SiteMenuUtils.getMenuPages(host)) {
            if (page.getPageType() != null && page.getPageType().intValue() == pageType) {
                return page;
            }
        }
        return null;
    }

    private String pathSlugOrNull(SitePage page) {
        if (page == null) {
            return null;
        }
        String slug = page.resolvePathSlug();
        return StringUtils.hasText(slug) ? slug : null;
    }

    private String schemePrefix(String host) {
        return "https://" + host;
    }

    private static class ParsedRequest {
        String lang;
        String menuName;
        String lastSegment;
        boolean documents;
        boolean products;
    }
}
