/*
 * Copyright 2020-2026 Equinix, Inc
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

package org.killbill.billing.util.currency;

import java.math.BigDecimal;

import org.joda.money.CurrencyUnit;
import org.killbill.billing.catalog.api.Currency;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestKillBillMoney {

    @Test(groups = "fast", description = "Alternative currencies come from CurrencyDataExtension.csv")
    public void testAlternativeCurrencyDecimalPlaces() {
        Assert.assertEquals(CurrencyUnit.of("BTC").getDecimalPlaces(), 8);
        // Nano (XNO): 6 places, i.e. 0.000001 XNO, the nano_node's default receive_minimum
        Assert.assertEquals(CurrencyUnit.of("XNO").getDecimalPlaces(), 6);
        Assert.assertTrue(CurrencyUnit.of("XNO").getDecimalPlaces() <= KillBillMoney.MAX_SCALE);
    }

    @Test(groups = "fast")
    public void testRounding() {
        Assert.assertEquals(KillBillMoney.of(new BigDecimal("10.123456789"), Currency.BTC), new BigDecimal("10.12345679"));
        Assert.assertEquals(KillBillMoney.of(new BigDecimal("10.005"), Currency.USD), new BigDecimal("10.01"));
    }
}
