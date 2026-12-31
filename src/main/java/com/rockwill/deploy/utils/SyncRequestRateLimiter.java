package com.rockwill.deploy.utils;

import com.rockwill.deploy.vo.StandaloneSyncEntityType;
import com.rockwill.deploy.vo.StandaloneSyncEvent;
import lombok.Value;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** 按部署域名、实体类型、ID 和刷新语种限制静态化同步频率。 */
public final class SyncRequestRateLimiter {
    private static final long WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final Map<SyncKey, Long> acceptedRequests = new LinkedHashMap<>();
    private final LongSupplier nanoTime;

    public SyncRequestRateLimiter() {
        this(System::nanoTime);
    }

    SyncRequestRateLimiter(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    /** 尝试放行同步请求，返回还需等待的秒数，0 表示已放行。language 为归一化后的语种。 */
    public synchronized long acquire(StandaloneSyncEvent event, String language) {
        long now = nanoTime.getAsLong();
        // 按放行顺序清理，到达第一条未过期记录即可停止。
        Iterator<Long> acceptedTimes = acceptedRequests.values().iterator();
        while (acceptedTimes.hasNext() && now - acceptedTimes.next() >= WINDOW_NANOS) {
            acceptedTimes.remove();
        }

        boolean allDocumentLanguages = event.getEntityType() == StandaloneSyncEntityType.DOCUMENT_CATEGORY
                && event.getLang() == null;
        SyncKey key = new SyncKey(event.getDeployDomain(), event.getEntityType(), event.getEntityId(),
                language, allDocumentLanguages);
        Long acceptedAt = acceptedRequests.putIfAbsent(key, now);
        if (acceptedAt == null) {
            return 0;
        }
        long remainingNanos = WINDOW_NANOS - (now - acceptedAt);
        return TimeUnit.NANOSECONDS.toSeconds(remainingNanos - 1) + 1;
    }

    @Value
    private static class SyncKey {
        String domain;
        StandaloneSyncEntityType entityType;
        Long entityId;
        String language;
        boolean allDocumentLanguages;
    }
}
