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

package org.killbill.billing.server.modules;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jakarta.servlet.Filter;
import jakarta.servlet.ServletContext;

import org.apache.shiro.guice.web.ShiroWebModule;
import org.apache.shiro.realm.SimpleAccountRealm;
import org.apache.shiro.web.filter.PathMatchingFilter;
import org.killbill.billing.jaxrs.resources.JaxrsResource;
import org.killbill.billing.server.modules.KillBillShiroWebModule.BearerHttpAuthenticationPermissiveFilter;
import org.killbill.billing.server.modules.KillBillShiroWebModule.CorsBasicHttpAuthenticationFilter;
import org.killbill.billing.server.modules.KillBillShiroWebModule.CorsBasicHttpAuthenticationOptionalFilter;
import org.mockito.Mockito;
import org.testng.Assert;
import org.testng.annotations.Test;

import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Key;

public class TestShiroWebModuleFilterChains {

    @Test(groups = "fast", description = "A filter used in several chains (the Bearer filter) applies to all of them")
    public void testFilterInSeveralChainsKeepsAllPatterns() throws Exception {
        // Same chains as KillBillShiroWebModule#configureShiroForRBAC
        final Injector injector = Guice.createInjector(new ShiroWebModule(Mockito.mock(ServletContext.class)) {
            @Override
            protected void configureShiroWeb() {
                bindRealm().toInstance(new SimpleAccountRealm());
                addFilterChain(JaxrsResource.PREFIX + "/**", Key.get(BearerHttpAuthenticationPermissiveFilter.class), Key.get(CorsBasicHttpAuthenticationFilter.class));
                addFilterChain(JaxrsResource.PLUGINS_PATH + "/**", Key.get(BearerHttpAuthenticationPermissiveFilter.class), Key.get(CorsBasicHttpAuthenticationOptionalFilter.class));
                expose(BearerHttpAuthenticationPermissiveFilter.class);
                expose(CorsBasicHttpAuthenticationFilter.class);
                expose(CorsBasicHttpAuthenticationOptionalFilter.class);
            }

            @Override
            public List<FilterConfig<? extends Filter>> globalFilters() {
                return List.of();
            }
        });

        Assert.assertEquals(appliedPaths(injector.getInstance(BearerHttpAuthenticationPermissiveFilter.class)).keySet(),
                            Set.of(JaxrsResource.PREFIX + "/**", JaxrsResource.PLUGINS_PATH + "/**"));
        Assert.assertEquals(appliedPaths(injector.getInstance(CorsBasicHttpAuthenticationFilter.class)).keySet(), Set.of(JaxrsResource.PREFIX + "/**"));
        Assert.assertEquals(appliedPaths(injector.getInstance(CorsBasicHttpAuthenticationOptionalFilter.class)).keySet(), Set.of(JaxrsResource.PLUGINS_PATH + "/**"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> appliedPaths(final PathMatchingFilter filter) throws Exception {
        final Field appliedPaths = PathMatchingFilter.class.getDeclaredField("appliedPaths");
        appliedPaths.setAccessible(true);
        return (Map<String, Object>) appliedPaths.get(filter);
    }
}
