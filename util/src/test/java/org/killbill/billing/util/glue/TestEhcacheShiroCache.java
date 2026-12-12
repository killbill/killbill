/*
 * Copyright 2014-2026 The Billing Project, LLC
 *
 * The Billing Project licenses this file to you under the Apache License, version 2.0
 * (the "License"); you may not use this file except in compliance with the
 * License.  You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.  See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */

package org.killbill.billing.util.glue;

import java.util.Set;

import org.ehcache.CacheManager;
import org.ehcache.config.builders.CacheConfigurationBuilder;
import org.ehcache.config.builders.CacheManagerBuilder;
import org.ehcache.config.builders.ResourcePoolsBuilder;
import org.killbill.billing.util.UtilTestSuiteNoDB;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

public class TestEhcacheShiroCache extends UtilTestSuiteNoDB {

    private CacheManager cacheManager;
    private EhcacheShiroCache<String, String> shiroCache;

    @BeforeMethod(groups = "fast")
    public void setUpCache() {
        cacheManager = CacheManagerBuilder.newCacheManagerBuilder()
                                          .withCache("shiro-test",
                                                     CacheConfigurationBuilder.newCacheConfigurationBuilder(Object.class, Object.class, ResourcePoolsBuilder.heap(100)))
                                          .build(true);
        shiroCache = new EhcacheShiroCache<>(cacheManager.getCache("shiro-test", Object.class, Object.class));
    }

    @AfterMethod(groups = "fast")
    public void tearDownCache() {
        cacheManager.close();
    }

    @Test(groups = "fast")
    public void testPutGetRemoveReturnPreviousValues() {
        Assert.assertNull(shiroCache.get("k"));
        Assert.assertNull(shiroCache.get(null));

        Assert.assertNull(shiroCache.put("k", "v1"));
        Assert.assertEquals(shiroCache.put("k", "v2"), "v1");
        Assert.assertEquals(shiroCache.get("k"), "v2");

        Assert.assertEquals(shiroCache.remove("k"), "v2");
        Assert.assertNull(shiroCache.get("k"));
        Assert.assertNull(shiroCache.remove("k"));
    }

    @Test(groups = "fast")
    public void testSizeKeysValuesAndClear() {
        Assert.assertEquals(shiroCache.size(), 0);
        Assert.assertTrue(shiroCache.keys().isEmpty());

        shiroCache.put("a", "1");
        shiroCache.put("b", "2");

        Assert.assertEquals(shiroCache.size(), 2);
        final Set<String> keys = shiroCache.keys();
        Assert.assertEquals(keys, Set.of("a", "b"));
        Assert.assertEqualsNoOrder(shiroCache.values().toArray(), new Object[]{"1", "2"});

        shiroCache.clear();
        Assert.assertEquals(shiroCache.size(), 0);
        Assert.assertTrue(shiroCache.values().isEmpty());
    }

    @Test(groups = "fast", expectedExceptions = IllegalArgumentException.class)
    public void testRejectsNullCache() {
        new EhcacheShiroCache<String, String>(null);
    }
}
