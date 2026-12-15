package dev.mineage.voterewards;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Server-thread indexes. Only a change in eligibility, intake, or a retry wakes a waiting reward. */
final class DeliveryQueue {
    private final Map<String, Set<String>> byPlayer = new HashMap<>();
    private final Set<String> scheduled = new LinkedHashSet<>();

    void clear() {
        byPlayer.clear();
        clearScheduled();
    }

    void clearScheduled() {
        scheduled.clear();
    }

    void index(String name, String id) {
        byPlayer.computeIfAbsent(DB.key(name), key -> new LinkedHashSet<>()).add(id);
    }

    void remove(String name, String id) {
        scheduled.remove(id);
        String key = DB.key(name);
        Set<String> ids = byPlayer.get(key);
        if (ids != null && ids.remove(id) && ids.isEmpty()) byPlayer.remove(key);
    }

    Set<String> idsFor(String name) {
        return byPlayer.getOrDefault(DB.key(name), Collections.emptySet());
    }

    void offer(String id) {
        scheduled.add(id);
    }

    void offerPlayer(String name) {
        // A new receipt may already be scheduled ahead of an older offline reward.
        // Keep the scheduled prefix in place, then append the remaining IDs in vote order.
        boolean append = false;
        for (String id : idsFor(name)) {
            if (!append && scheduled.contains(id)) continue;
            append = true;
            scheduled.remove(id);
            scheduled.add(id);
        }
    }

    String poll() {
        Iterator<String> it = scheduled.iterator();
        if (!it.hasNext()) return null;
        String id = it.next();
        it.remove();
        return id;
    }
}
