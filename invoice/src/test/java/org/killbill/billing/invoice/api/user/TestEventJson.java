/*
 * Copyright 2010-2013 Ning, Inc.
 *
 * Ning licenses this file to you under the Apache License, version 2.0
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

package org.killbill.billing.invoice.api.user;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import org.joda.time.DateTime;
import org.joda.time.LocalDate;
import org.killbill.billing.catalog.api.Currency;
import org.killbill.billing.events.InvoiceCreationInternalEvent;
import org.killbill.billing.events.InvoiceNotificationInternalEvent;
import org.killbill.billing.events.NullInvoiceInternalEvent;
import org.killbill.billing.invoice.InvoiceTestSuiteNoDB;
import org.killbill.billing.util.jackson.ObjectMapper;
import org.testng.Assert;
import org.testng.annotations.Test;

public class TestEventJson extends InvoiceTestSuiteNoDB {

    private static final ObjectMapper mapper = new ObjectMapper();

    @Test(groups = "fast")
    public void testInvoiceCreationEvent() throws Exception {
        final InvoiceCreationInternalEvent e = new DefaultInvoiceCreationEvent(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal(12.0), Currency.USD, 1L, 2L, null);
        final String json = mapper.writeValueAsString(e);
        final Object obj = mapper.readValue(json, DefaultInvoiceCreationEvent.class);
        Assert.assertEquals(obj, e);
    }

    @Test(groups = "fast")
    public void testInvoiceCorrectionEvent() throws Exception {
        final UUID correctionId = UUID.randomUUID();
        final List<UUID> originals = List.of(UUID.randomUUID(), UUID.randomUUID());
        final DefaultInvoiceCorrectionEvent e = new DefaultInvoiceCorrectionEvent(correctionId, originals, UUID.randomUUID(), true, 1L, 2L, null);
        final String json = mapper.writeValueAsString(e);
        final DefaultInvoiceCorrectionEvent obj = mapper.readValue(json, DefaultInvoiceCorrectionEvent.class);
        Assert.assertEquals(obj, e);
        Assert.assertEquals(obj.getOriginalInvoiceIds(), originals);
        Assert.assertTrue(obj.isImmutableMode());
    }

    @Test(groups = "fast")
    public void testOptionalCorrectionFieldsRoundTrip() throws Exception {
        final DefaultInvoiceCreationEvent creation = new DefaultInvoiceCreationEvent(UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, Currency.USD, Boolean.TRUE, 1L, 2L, null);
        Assert.assertEquals(mapper.readValue(mapper.writeValueAsString(creation), DefaultInvoiceCreationEvent.class), creation);

        final DefaultInvoiceAdjustmentEvent adjustment = new DefaultInvoiceAdjustmentEvent(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1L, 2L, null);
        Assert.assertEquals(mapper.readValue(mapper.writeValueAsString(adjustment), DefaultInvoiceAdjustmentEvent.class), adjustment);
    }

    @Test(groups = "fast")
    public void testOptionalCorrectionFieldsAbsentWhenNotSet() throws Exception {
        final DefaultInvoiceCreationEvent creation = new DefaultInvoiceCreationEvent(UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, Currency.USD, 1L, 2L, null);
        Assert.assertFalse(mapper.writeValueAsString(creation).contains("correction"));
        Assert.assertNull(creation.getCorrection());

        final DefaultInvoiceAdjustmentEvent adjustment = new DefaultInvoiceAdjustmentEvent(UUID.randomUUID(), UUID.randomUUID(), 1L, 2L, null);
        Assert.assertFalse(mapper.writeValueAsString(adjustment).contains("correctionInvoiceId"));
    }

    @Test(groups = "fast")
    public void testEventsWithoutOptionalFieldsStillDeserialize() throws Exception {
        // JSON as written by a node without the optional fields
        final UUID invoiceId = UUID.randomUUID();
        final UUID accountId = UUID.randomUUID();
        final DefaultInvoiceCreationEvent creation = mapper.readValue("{\"invoiceId\":\"" + invoiceId + "\",\"accountId\":\"" + accountId + "\",\"amountOwed\":12,\"currency\":\"USD\",\"searchKey1\":1,\"searchKey2\":2}", DefaultInvoiceCreationEvent.class);
        Assert.assertNull(creation.getCorrection());
        final DefaultInvoiceAdjustmentEvent adjustment = mapper.readValue("{\"invoiceId\":\"" + invoiceId + "\",\"accountId\":\"" + accountId + "\",\"searchKey1\":1,\"searchKey2\":2}", DefaultInvoiceAdjustmentEvent.class);
        Assert.assertNull(adjustment.getCorrectionInvoiceId());
    }

    @Test(groups = "fast")
    public void testInvoiceNotificationEvent() throws Exception {

        final InvoiceNotificationInternalEvent e = new DefaultInvoiceNotificationInternalEvent(UUID.randomUUID(), new BigDecimal(12.0), Currency.USD, new DateTime(), 1L, 2L, null);
        final String json = mapper.writeValueAsString(e);

        final Object obj = mapper.readValue(json, DefaultInvoiceNotificationInternalEvent.class);
        Assert.assertEquals(obj, e);
    }

    @Test(groups = "fast")
    public void testEmptyInvoiceEvent() throws Exception {
        final NullInvoiceInternalEvent e = new DefaultNullInvoiceEvent(UUID.randomUUID(), new LocalDate(), 1L, 2L, null);
        final String json = mapper.writeValueAsString(e);

        final Object obj = mapper.readValue(json, DefaultNullInvoiceEvent.class);
        Assert.assertEquals(obj, e);
    }
}
