/*
 * Copyright 2026 The Billing Project, LLC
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

package org.killbill.billing.invoice.config;

import java.util.HashMap;
import java.util.Map;

import org.killbill.billing.callcontext.InternalTenantContext;
import org.killbill.billing.util.config.definition.InvoiceConfig;
import org.killbill.billing.util.config.tenant.CacheConfig;
import org.killbill.billing.util.config.tenant.PerTenantConfig;
import org.mockito.Mockito;
import org.skife.config.AugmentedConfigurationObjectFactory;
import org.skife.config.ConfigSource;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestMultiTenantInvoiceConfig {

    private static final String PROPERTY = "org.killbill.invoice.immutableCommittedInvoices";

    @Test(groups = "fast")
    public void testDefaultIsDisabled() {
        final InvoiceConfig staticConfig = buildStaticConfig(null);
        final MultiTenantInvoiceConfig multiTenantConfig = buildMultiTenantConfig(staticConfig, new PerTenantConfig());

        Assert.assertFalse(staticConfig.isCommittedInvoiceImmutable());
        Assert.assertFalse(multiTenantConfig.isCommittedInvoiceImmutable());
    }

    @Test(groups = "fast")
    public void testTenantOverride() {
        final InvoiceConfig staticConfig = buildStaticConfig("false");
        final PerTenantConfig tenantConfig = new PerTenantConfig();
        tenantConfig.put(PROPERTY, "true");
        final MultiTenantInvoiceConfig multiTenantConfig = buildMultiTenantConfig(staticConfig, tenantConfig);

        Assert.assertTrue(multiTenantConfig.isCommittedInvoiceImmutable(Mockito.mock(InternalTenantContext.class)));
    }

    @Test(groups = "fast")
    public void testTenantOverrideCanDisableStaticValue() {
        final InvoiceConfig staticConfig = buildStaticConfig("true");
        final PerTenantConfig tenantConfig = new PerTenantConfig();
        tenantConfig.put(PROPERTY, "false");
        final MultiTenantInvoiceConfig multiTenantConfig = buildMultiTenantConfig(staticConfig, tenantConfig);

        Assert.assertFalse(multiTenantConfig.isCommittedInvoiceImmutable(Mockito.mock(InternalTenantContext.class)));
    }

    @Test(groups = "fast")
    public void testTenantOverrideFallsBackToStaticValue() {
        final InvoiceConfig staticConfig = buildStaticConfig("true");
        final MultiTenantInvoiceConfig multiTenantConfig = buildMultiTenantConfig(staticConfig, new PerTenantConfig());

        Assert.assertTrue(multiTenantConfig.isCommittedInvoiceImmutable(Mockito.mock(InternalTenantContext.class)));
    }

    private InvoiceConfig buildStaticConfig(final String value) {
        final Map<String, String> properties = new HashMap<>();
        if (value != null) {
            properties.put(PROPERTY, value);
        }
        final ConfigSource configSource = properties::get;
        return new AugmentedConfigurationObjectFactory(configSource).build(InvoiceConfig.class);
    }

    private MultiTenantInvoiceConfig buildMultiTenantConfig(final InvoiceConfig staticConfig, final PerTenantConfig tenantConfig) {
        final CacheConfig cacheConfig = Mockito.mock(CacheConfig.class);
        Mockito.when(cacheConfig.getPerTenantConfig(Mockito.any(InternalTenantContext.class))).thenReturn(tenantConfig);
        return new MultiTenantInvoiceConfig(staticConfig, cacheConfig);
    }
}
