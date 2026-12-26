package peergos.server.tests;

import org.junit.*;
import peergos.server.util.*;

public class WeightedLRUCacheTests {

    @Test
    public void theLeastRecentlyUsedGoOnceTheWeightPassesItsLimit() {
        WeightedLRUCache<String, byte[]> cache = new WeightedLRUCache<>(100, v -> v.length);
        cache.put("a", new byte[40]);
        cache.put("b", new byte[40]);
        cache.get("a");
        cache.put("c", new byte[40]);
        Assert.assertNull("the least recently used went", cache.get("b"));
        Assert.assertNotNull(cache.get("a"));
        Assert.assertNotNull(cache.get("c"));
        Assert.assertEquals(80, cache.weight());

        cache.put("a", new byte[10]);
        Assert.assertEquals("a replaced value's weight is taken off", 50, cache.weight());
        cache.remove("c");
        Assert.assertEquals(10, cache.weight());

        cache.put("big", new byte[500]);
        Assert.assertNotNull("one entry over the limit is still kept", cache.get("big"));
        Assert.assertEquals(1, cache.size());
        cache.clear();
        Assert.assertEquals(0, cache.weight());
    }
}
