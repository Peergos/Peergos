package peergos.server.util;

import java.util.*;
import java.util.function.*;

/** Least recently used entries go first once their total weight passes a limit. Only get, put, remove and clear
 *  keep the weight, so use no other way to change it.
 */
public class WeightedLRUCache<K, V> {
    private final LinkedHashMap<K, V> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<K, Long> weights = new HashMap<>();
    private final ToLongFunction<V> weigher;
    private final long maxWeight;
    private long weight;

    public WeightedLRUCache(long maxWeight, ToLongFunction<V> weigher) {
        this.maxWeight = maxWeight;
        this.weigher = weigher;
    }

    public synchronized V get(K key) {
        return entries.get(key);
    }

    public synchronized V put(K key, V value) {
        long w = weigher.applyAsLong(value);
        V old = entries.put(key, value);
        Long oldWeight = weights.put(key, w);
        weight += w - (oldWeight == null ? 0 : oldWeight);
        Iterator<Map.Entry<K, V>> eldest = entries.entrySet().iterator();
        while (weight > maxWeight && entries.size() > 1 && eldest.hasNext()) {
            K k = eldest.next().getKey();
            if (k.equals(key))
                continue;
            eldest.remove();
            weight -= weights.remove(k);
        }
        return old;
    }

    public synchronized V remove(K key) {
        V old = entries.remove(key);
        Long w = weights.remove(key);
        if (w != null)
            weight -= w;
        return old;
    }

    public synchronized void clear() {
        entries.clear();
        weights.clear();
        weight = 0;
    }

    public synchronized long weight() {
        return weight;
    }

    public synchronized int size() {
        return entries.size();
    }
}
