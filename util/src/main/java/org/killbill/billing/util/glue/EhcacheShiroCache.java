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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.shiro.cache.Cache;
import org.apache.shiro.cache.CacheException;

/**
 * Shiro {@link Cache} backed by an Ehcache 3 cache (replaces shiro-ehcache3, which targets Shiro 1.x).
 */
class EhcacheShiroCache<K, V> implements Cache<K, V> {

    private final org.ehcache.Cache<Object, Object> cache;

    EhcacheShiroCache(final org.ehcache.Cache<Object, Object> cache) {
        if (cache == null) {
            throw new IllegalArgumentException("Cache argument cannot be null");
        }
        this.cache = cache;
    }

    @Override
    public V get(final K key) throws CacheException {
        if (key == null) {
            return null;
        }
        try {
            return cast(cache.get(key));
        } catch (final RuntimeException e) {
            throw new CacheException(e);
        }
    }

    @Override
    public V put(final K key, final V value) throws CacheException {
        try {
            final V previous = cast(cache.get(key));
            cache.put(key, value);
            return previous;
        } catch (final RuntimeException e) {
            throw new CacheException(e);
        }
    }

    @Override
    public V remove(final K key) throws CacheException {
        try {
            final V previous = cast(cache.get(key));
            cache.remove(key);
            return previous;
        } catch (final RuntimeException e) {
            throw new CacheException(e);
        }
    }

    @Override
    public void clear() throws CacheException {
        try {
            cache.clear();
        } catch (final RuntimeException e) {
            throw new CacheException(e);
        }
    }

    @Override
    public int size() {
        int size = 0;
        for (final org.ehcache.Cache.Entry<Object, Object> ignored : cache) {
            size++;
        }
        return size;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Set<K> keys() {
        final Set<K> keys = new HashSet<>();
        for (final org.ehcache.Cache.Entry<Object, Object> entry : cache) {
            keys.add((K) entry.getKey());
        }
        return Collections.unmodifiableSet(keys);
    }

    @Override
    public Collection<V> values() {
        final List<V> values = new ArrayList<>();
        for (final org.ehcache.Cache.Entry<Object, Object> entry : cache) {
            values.add(cast(entry.getValue()));
        }
        return Collections.unmodifiableList(values);
    }

    @SuppressWarnings("unchecked")
    private V cast(final Object value) {
        return (V) value;
    }
}
