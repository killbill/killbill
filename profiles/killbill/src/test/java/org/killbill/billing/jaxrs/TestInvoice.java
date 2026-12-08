/*
 * Copyright 2010-2013 Ning, Inc.
 * Copyright 2014-2020 Groupon, Inc
 * Copyright 2014-2020 The Billing Project, LLC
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

package org.killbill.billing.jaxrs;

import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.ProductCategory;
import org.killbill.billing.client.JaxrsResource;
import org.killbill.billing.client.KillBillClientException;
import org.killbill.billing.client.KillBillHttpClient;
import org.killbill.billing.client.RequestOptions;
import org.killbill.billing.client.model.InvoiceItems;
import org.killbill.billing.client.model.InvoicePayments;
import org.killbill.billing.client.model.Invoices;
import org.killbill.billing.client.model.Tags;
import org.killbill.billing.client.model.gen.Account;
import org.killbill.billing.client.model.gen.AuditLog;
import org.killbill.billing.client.model.gen.Invoice;
import org.killbill.billing.client.model.gen.InvoiceDryRun;
import org.killbill.billing.client.model.gen.InvoiceItem;
import org.killbill.billing.client.model.gen.InvoicePayment;
import org.killbill.billing.client.model.gen.PaymentMethod;
import org.killbill.billing.client.model.gen.Subscription;
import org.killbill.billing.entitlement.api.SubscriptionEventType;
import org.killbill.billing.invoice.api.DryRunType;
import org.killbill.billing.invoice.api.InvoiceItemType;
import org.killbill.billing.invoice.api.InvoiceStatus;
import org.killbill.billing.notification.plugin.api.ExtBusEventType;
import org.killbill.billing.payment.provider.ExternalPaymentProviderPlugin;
import org.killbill.billing.tenant.api.TenantKV.TenantKey;
import org.killbill.billing.util.api.AuditLevel;
import org.killbill.billing.util.tag.ControlTagType;
import org.testng.Assert;
import org.testng.annotations.Test;
import org.testng.util.Strings;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

public class TestInvoice extends TestJaxrsBase {



    @Test(groups = "slow", description = "Can search and retrieve invoices with and without items")
    public void testInvoiceOk() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 2);
        for (final Invoice invoiceJson : invoices) {
            Assert.assertEquals(invoiceJson.getAuditLogs().size(), 1);
            final AuditLog auditLogJson = invoiceJson.getAuditLogs().get(0);
            Assert.assertEquals(auditLogJson.getChangeType(), "INSERT");
            Assert.assertEquals(auditLogJson.getChangedBy(), "SubscriptionBaseTransition");
            Assert.assertFalse(auditLogJson.getChangeDate().isBefore(initialDate));
            Assert.assertNotNull(auditLogJson.getUserToken());
            Assert.assertNull(auditLogJson.getReasonCode());
            Assert.assertNull(auditLogJson.getComments());
        }

        final Invoice invoiceJson = invoices.get(0);
        assertEquals(invoiceJson.getItems().size(), 1);
        final InvoiceItem invoiceItem = invoiceJson.getItems().get(0);
        assertEquals(invoiceItem.getProductName(), "Shotgun");

        assertEquals(invoiceItem.getPrettyProductName(), "Shotgun");
        assertEquals(invoiceItem.getPlanName(), "shotgun-monthly");
        assertEquals(invoiceItem.getPrettyPlanName(), "Shotgun Monthly");
        assertEquals(invoiceItem.getPhaseName(), "shotgun-monthly-trial");
        assertEquals(invoiceItem.getPrettyPhaseName(), "shotgun-monthly-trial");

        // Check item is correctly returned with catalog effective date
        assertEquals(invoiceItem.getCatalogEffectiveDate().toInstant(), java.time.Instant.parse("2011-01-01T00:00:00Z"));

        assertEquals(invoiceApi.getInvoice(invoiceJson.getInvoiceId(), Boolean.TRUE, AuditLevel.NONE, requestOptions).getItems().size(), invoiceJson.getItems().size());
        assertEquals(invoiceApi.getInvoiceByNumber(Integer.valueOf(invoiceJson.getInvoiceNumber()), Boolean.FALSE, AuditLevel.NONE, requestOptions).getItems().size(), invoiceJson.getItems().size());
        assertEquals(invoiceApi.getInvoiceByItemId(invoiceItem.getInvoiceItemId(), false, AuditLevel.NONE, requestOptions).getItems().size(), invoiceJson.getItems().size());

        // Check we can retrieve an individual invoice
        final Invoice firstInvoice = invoiceApi.getInvoice(invoiceJson.getInvoiceId(), false, AuditLevel.FULL, requestOptions);
        assertEquals(firstInvoice, invoiceJson);

        // Check we can retrieve the invoice by number
        final Invoice firstInvoiceByNumberJson = invoiceApi.getInvoiceByNumber(Integer.valueOf(invoiceJson.getInvoiceNumber()), false, AuditLevel.FULL, requestOptions);
        assertEquals(firstInvoiceByNumberJson, invoiceJson);

        // Check we can retrieve the HTML version
        final String htmlInvoice = invoiceApi.getInvoiceAsHTML(invoiceJson.getInvoiceId(), requestOptions);
      
      //Disabled this test as different output is produced by Java 8 and Java 11.
        
//        assertEquals(htmlInvoice,"<!doctype html>\r\n" + 
//        		"<html>\r\n" + 
//        		"<head>\r\n" + 
//        		"    <meta charset=\"utf-8\">\r\n" + 
//        		"    <title>invoiceTitle</title>\r\n" + 
//        		"    <style>\r\n" + 
//        		"        /*!\r\n" + 
//        		"         * https://www.sparksuite.com/open-source/invoice.html\r\n" + 
//        		"         * Licensed under MIT (https://github.com/twbs/bootstrap/blob/master/LICENSE)\r\n" + 
//        		"         */\r\n" + 
//        		"        .invoice-box{max-width:800px;margin:auto;padding:30px;border:1px solid #eee;box-shadow:0 0 10px rgba(0,0,0,.15);font-size:16px;line-height:24px;font-family:'Helvetica Neue',Helvetica,Helvetica,Arial,sans-serif;color:#555}.invoice-box table{width:100%;line-height:inherit;text-align:left}.invoice-box table td{padding:5px;vertical-align:top}.invoice-box table tr td:nth-child(3){text-align:right}.invoice-box table tr.top table td{padding-bottom:20px}.invoice-box table tr.top table td.title{font-size:45px;line-height:45px;color:#333}.invoice-box table tr.information table td{padding-bottom:40px}.invoice-box table tr.heading td{background:#eee;border-bottom:1px solid #ddd;font-weight:700}.invoice-box table tr.details td{padding-bottom:20px}.invoice-box table tr.item td{border-bottom:1px solid #eee}.invoice-box table tr.item.last td{border-bottom:none}.invoice-box table tr.total td:nth-child(3){border-top:2px solid #eee;font-weight:700}@media only screen and (max-width:600px){.invoice-box table tr.top table td{width:100%;display:block;text-align:center}.invoice-box table tr.information table td{width:100%;display:block;text-align:center}}.rtl{direction:rtl;font-family:Tahoma,'Helvetica Neue',Helvetica,Helvetica,Arial,sans-serif}.rtl table{text-align:right}.rtl table tr td:nth-child(3){text-align:left}\r\n" + 
//        		"    </style>\r\n" + 
//        		"</head>\r\n" + 
//        		"<body>\r\n" + 
//        		"<div class=\"invoice-box\">\r\n" + 
//        		"    <table cellpadding=\"0\" cellspacing=\"0\">\r\n" + 
//        		"        <tr class=\"top\">\r\n" + 
//        		"            <td colspan=\"3\">\r\n" + 
//        		"                <table>\r\n" + 
//        		"                    <tr>\r\n" + 
//        		"                        <td class=\"title\">\r\n" + 
//        		"                            <img src=\"https://raw.githubusercontent.com/killbill/killbill-docs/v3/userguide/assets/img/logo.png\" style=\"width:100%; max-width:300px;\">\r\n" + 
//        		"                        </td>\r\n" + 
//        		"                        <td></td>\r\n" + 
//        		"                        <td>\r\n" + 
//        		"                            invoiceTitle INV#"+invoiceJson.getInvoiceNumber()+"<br>\r\n" + 
//        		"                            invoiceDate25 avr. 2012\r\n" + 
//        		"                        </td>\r\n" + 
//        		"                    </tr>\r\n" + 
//        		"                </table>\r\n" + 
//        		"            </td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"        <tr class=\"information\">\r\n" + 
//        		"            <td colspan=\"3\">\r\n" + 
//        		"                <table>\r\n" + 
//        		"                    <tr>\r\n" + 
//        		"                        <td>\r\n" + 
//        		"                            companyName<br>\r\n" + 
//        		"                            companyAddress<br>\r\n" + 
//        		"                            companyCityProvincePostalCode<br>\r\n" + 
//        		"                            companyCountry\r\n" + 
//        		"                        </td>\r\n" + 
//        		"                        <td></td>\r\n" + 
//        		"                        <td>\r\n" + 
//        		"                            "+accountJson.getName()+"<br>\r\n"+
//        		"                            Renault<br>\r\n" + 
//        		"                            12 rue des ecoles<br>\r\n" + 
//        		"                            Quelque part, Poitou 44 567<br>\r\n" + 
//        		"                            France\r\n" + 
//        		"                        </td>\r\n" + 
//        		"                    </tr>\r\n" + 
//        		"                </table>\r\n" + 
//        		"            </td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"        <tr class=\"heading\">\r\n" + 
//        		"            <td>invoiceItemServicePeriod</td>\r\n" + 
//        		"            <td>invoiceItemDescription</td>\r\n" + 
//        		"            <td>invoiceItemAmount</td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"            <tr class=\"item last\">\r\n" + 
//        		"                <td>25 avr. 2012</td>\r\n" + 
//        		"                <td>Shotgun Monthly</td>\r\n" + 
//        		"                <td>0,00 USD</td>\r\n" + 
//        		"            </tr>\r\n" + 
//        		"        <tr class=\"total\">\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td>invoiceAmount0,00 US$</td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"        <tr class=\"total\">\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td>invoiceAmountPaid0,00 US$</td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"        <tr class=\"total\">\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td></td>\r\n" + 
//        		"            <td>invoiceBalance0,00 US$</td>\r\n" + 
//        		"        </tr>\r\n" + 
//        		"    </table>\r\n" + 
//        		"</div>\r\n" + 
//        		"</body>\r\n" + 
//        		"</html>"
//        		 );

        // Then create a dryRun for next upcoming invoice
        final InvoiceDryRun dryRunArg = new InvoiceDryRun().setDryRunType(DryRunType.UPCOMING_INVOICE);

        final Invoice dryRunInvoice = invoiceApi.generateDryRunInvoice(dryRunArg, accountJson.getAccountId(), null, NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(dryRunInvoice.getBalance(), new BigDecimal("249.95"));
        assertEquals(dryRunInvoice.getTargetDate(), LocalDate.of(2012, 6, 25));
        assertEquals(dryRunInvoice.getItems().size(), 1);
        assertEquals(dryRunInvoice.getItems().get(0).getStartDate(), LocalDate.of(2012, 6, 25));
        assertEquals(dryRunInvoice.getItems().get(0).getEndDate(), LocalDate.of(2012, 7, 25));
        assertEquals(dryRunInvoice.getItems().get(0).getAmount(), new BigDecimal("249.95"));

        final LocalDate futureDate = dryRunInvoice.getTargetDate();
        // The one more time with no DryRun
        invoiceApi.createFutureInvoice(accountJson.getAccountId(), futureDate, NULL_PLUGIN_PROPERTIES, requestOptions);

        // Check again # invoices, should be 3 this time
        final List<Invoice> newInvoiceList = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions);
        assertEquals(newInvoiceList.size(), 3);
    }

    @Test(groups = "slow")
    public void testGetInvoicesWithFilters() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2021, 4, 18, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 2);

        final String invoiceId1 = invoices.get(0).getInvoiceId().toString();
        final String invoiceId2 = invoices.get(1).getInvoiceId().toString();

        // Filter on dates only
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 18), LocalDate.of(2021, 5, 18), false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 2);

        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 18), LocalDate.of(2021, 5, 17), false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 1);

        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 19), LocalDate.of(2021, 5, 18), false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 1);

        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 19), LocalDate.of(2021, 5, 17), false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 0);

        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 19), LocalDate.of(2021, 5, 17), false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 0);

        // Filter on invoiceIds only
        String idFilter = Strings.join(",", new String[]{invoiceId1, invoiceId2});
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, idFilter, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 2);

        idFilter = invoiceId1;
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, idFilter, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 1);

        // Dates and id filter
        idFilter = Strings.join(",", new String[]{invoiceId1, invoiceId2});
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 18), LocalDate.of(2021, 5, 17), false, false, false, true, idFilter, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 1);

        idFilter = invoiceId1;
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 18), LocalDate.of(2021, 5, 17), false, false, false, true, idFilter, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 1);

        idFilter = invoiceId2;
        invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), LocalDate.of(2021, 4, 18), LocalDate.of(2021, 5, 17), false, false, false, true, idFilter, AuditLevel.FULL, requestOptions);
        assertEquals(invoices.size(), 0);


    }

    @Test(groups = "slow", description = "Can create a subscription in dryRun mode and get an invoice back")
    public void testDryRunSubscriptionCreate() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        // "Assault-Rifle", BillingPeriod.ANNUAL, "rescue", BillingActionPolicy.IMMEDIATE,
        final Account accountJson = createAccountWithDefaultPaymentMethod();
        final LocalDate effDt = initialDate.withZoneSameInstant(ZoneId.of(accountJson.getTimeZone())).toLocalDate();
        final InvoiceDryRun dryRunArg = new InvoiceDryRun(DryRunType.SUBSCRIPTION_ACTION, SubscriptionEventType.START_BILLING,
                                                          null, "Assault-Rifle", ProductCategory.BASE, BillingPeriod.ANNUAL, null, null, null, effDt, null, null, null);

        final LocalDate targetDt1 = effDt;
        final Invoice dryRunInvoice1 = invoiceApi.generateDryRunInvoice(dryRunArg, accountJson.getAccountId(), targetDt1, NULL_PLUGIN_PROPERTIES, requestOptions);
        // One item for the FIXED price
        assertEquals(dryRunInvoice1.getItems().size(), 1);

        final LocalDate targetDt2 = effDt.plusDays(30);
        final Invoice dryRunInvoice2 = invoiceApi.generateDryRunInvoice(dryRunArg, accountJson.getAccountId(), targetDt2, NULL_PLUGIN_PROPERTIES, requestOptions);
        // One item for the RECURRING price validating the future targetDate
        assertEquals(dryRunInvoice2.getItems().size(), 1);
    }

    @Test(groups = "slow", description = "Can retrieve invoice payments")
    public void testInvoicePayments() throws Exception {
        clock.setTime(toJodaDateTime(ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault())));

        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(invoices.size(), 2);

        final Invoice invoiceWithPositiveAmount = invoices.stream()
                .filter(input -> input.getAmount().compareTo(BigDecimal.ZERO) > 0)
                .findFirst()
                .orElse(null);
        Assert.assertNotNull(invoiceWithPositiveAmount);

        final InvoicePayments objFromJson = invoiceApi.getPaymentsForInvoice(invoiceWithPositiveAmount.getInvoiceId(), requestOptions);
        assertEquals(objFromJson.size(), 1);
        assertEquals(invoiceWithPositiveAmount.getAmount().compareTo(objFromJson.get(0).getPurchasedAmount()), 0);
    }

    @Test(groups = "slow", description = "Can create an insta-payment")
    public void testInvoiceCreatePayment() throws Exception {
        clock.setTime(toJodaDateTime(ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault())));

        // STEPH MISSING SET ACCOUNT AUTO_PAY_OFF
        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions);
        assertEquals(invoices.size(), 2);

        for (final Invoice cur : invoices) {
            if (cur.getBalance().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }

            // CREATE PAYMENT
            final InvoicePayment invoicePayment = new InvoicePayment();
            invoicePayment.setPurchasedAmount(cur.getBalance());
            invoicePayment.setAccountId(accountJson.getAccountId());
            invoicePayment.setTargetInvoiceId(cur.getInvoiceId());
            final InvoicePayment objFromJson = invoiceApi.createInstantPayment(cur.getInvoiceId(), invoicePayment, true, Collections.emptyList(), null, requestOptions);
            assertEquals(cur.getBalance().compareTo(objFromJson.getPurchasedAmount()), 0);
        }
    }

    @Test(groups = "slow", description = "Can create an external payment")
    public void testExternalPayment() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Verify we didn't get any invoicePayment
        final List<InvoicePayment> noPaymentsFromJson = accountApi.getInvoicePayments(accountJson.getAccountId(), null, requestOptions);
        assertEquals(noPaymentsFromJson.size(), 0);

        // Get the invoices
        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions);
        // 2 invoices but look for the non zero dollar one
        assertEquals(invoices.size(), 2);
        final UUID invoiceId = invoices.get(1).getInvoiceId();

        // Post an external invoicePayment
        final InvoicePayment invoicePayment = new InvoicePayment();
        invoicePayment.setPurchasedAmount(BigDecimal.TEN);
        invoicePayment.setAccountId(accountJson.getAccountId());
        invoicePayment.setTargetInvoiceId(invoiceId);
        invoiceApi.createInstantPayment(invoiceId, invoicePayment, true, Collections.emptyList(), null, requestOptions);

        // Verify we indeed got the invoicePayment
        final List<InvoicePayment> paymentsFromJson = accountApi.getInvoicePayments(accountJson.getAccountId(), null, requestOptions);
        assertEquals(paymentsFromJson.size(), 1);
        assertEquals(paymentsFromJson.get(0).getPurchasedAmount().compareTo(BigDecimal.TEN), 0);
        assertEquals(paymentsFromJson.get(0).getTargetInvoiceId(), invoiceId);

        // Check the PaymentMethod from paymentMethodId returned in the Payment object
        final UUID paymentMethodId = paymentsFromJson.get(0).getPaymentMethodId();
        final PaymentMethod paymentMethodJson = paymentMethodApi.getPaymentMethod(paymentMethodId, null, requestOptions);
        assertEquals(paymentMethodJson.getPaymentMethodId(), paymentMethodId);
        assertEquals(paymentMethodJson.getAccountId(), accountJson.getAccountId());
        assertEquals(paymentMethodJson.getPluginName(), ExternalPaymentProviderPlugin.PLUGIN_NAME);
        assertNull(paymentMethodJson.getPluginInfo());
    }

    @Test(groups = "slow", description = "Can fully adjust an invoice item")
    public void testFullInvoiceItemAdjustment() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        // 2 invoices but look for the non zero dollar one
        assertEquals(invoices.size(), 2);
        final Invoice invoice = invoices.get(1);
        // Verify the invoice we picked is non zero
        assertEquals(invoice.getAmount().compareTo(BigDecimal.ZERO), 1);
        final InvoiceItem invoiceItem = invoice.getItems().get(0);
        // Verify the item we picked is non zero
        assertEquals(invoiceItem.getAmount().compareTo(BigDecimal.ZERO), 1);

        // Adjust the full amount
        final InvoiceItem adjustmentInvoiceItem = new InvoiceItem();
        adjustmentInvoiceItem.setAccountId(accountJson.getAccountId());
        adjustmentInvoiceItem.setInvoiceId(invoice.getInvoiceId());
        adjustmentInvoiceItem.setInvoiceItemId(invoiceItem.getInvoiceItemId());
        final String itemDetails = "{\n" +
                                   "  \"user\": \"admin\",\n" +
                                   "  \"reason\": \"SLA not met\"\n" +
                                   "}";
        adjustmentInvoiceItem.setItemDetails(itemDetails);
        invoiceApi.adjustInvoiceItem(invoice.getInvoiceId(), adjustmentInvoiceItem, null, NULL_PLUGIN_PROPERTIES, requestOptions);

        // Verify the new invoice balance is zero
        final Invoice adjustedInvoice = invoiceApi.getInvoice(invoice.getInvoiceId(), false, AuditLevel.FULL, requestOptions);
        assertEquals(adjustedInvoice.getAmount().compareTo(BigDecimal.ZERO), 0);

        final InvoiceItem createdAdjustment = adjustedInvoice.getItems().stream()
                .filter(input -> InvoiceItemType.ITEM_ADJ.equals(input.getItemType()))
                .findFirst().get();

        assertEquals(createdAdjustment.getItemDetails(), itemDetails);

        // Verify invoice audit logs
        Assert.assertEquals(adjustedInvoice.getAuditLogs().size(), 1);
        final AuditLog invoiceAuditLogJson = adjustedInvoice.getAuditLogs().get(0);
        Assert.assertEquals(invoiceAuditLogJson.getChangeType(), "INSERT");
        Assert.assertEquals(invoiceAuditLogJson.getChangedBy(), "SubscriptionBaseTransition");
        Assert.assertNotNull(invoiceAuditLogJson.getChangeDate());
        Assert.assertNotNull(invoiceAuditLogJson.getUserToken());
        Assert.assertNull(invoiceAuditLogJson.getReasonCode());
        Assert.assertNull(invoiceAuditLogJson.getComments());

        Assert.assertEquals(adjustedInvoice.getItems().size(), 2);

        // Verify invoice items audit logs

        // The first item is the original item
        Assert.assertEquals(adjustedInvoice.getItems().get(0).getAuditLogs().size(), 1);
        final AuditLog itemAuditLogJson = adjustedInvoice.getItems().get(0).getAuditLogs().get(0);
        Assert.assertEquals(itemAuditLogJson.getChangeType(), "INSERT");
        Assert.assertEquals(itemAuditLogJson.getChangedBy(), "SubscriptionBaseTransition");
        Assert.assertNotNull(itemAuditLogJson.getChangeDate());
        Assert.assertNotNull(itemAuditLogJson.getUserToken());
        Assert.assertNull(itemAuditLogJson.getReasonCode());
        Assert.assertNull(itemAuditLogJson.getComments());

        // The second one is the adjustment
        Assert.assertEquals(adjustedInvoice.getItems().get(1).getAuditLogs().size(), 1);
        final AuditLog adjustedItemAuditLogJson = adjustedInvoice.getItems().get(1).getAuditLogs().get(0);
        Assert.assertEquals(adjustedItemAuditLogJson.getChangeType(), "INSERT");
        Assert.assertEquals(adjustedItemAuditLogJson.getChangedBy(), createdBy);
        Assert.assertEquals(adjustedItemAuditLogJson.getReasonCode(), reason);
        Assert.assertEquals(adjustedItemAuditLogJson.getComments(), comment);
        Assert.assertNotNull(adjustedItemAuditLogJson.getChangeDate());
        Assert.assertNotNull(adjustedItemAuditLogJson.getUserToken());
    }

    @Test(groups = "slow", description = "Can partially adjust an invoice item")
    public void testPartialInvoiceItemAdjustment() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        // 2 invoices but look for the non zero dollar one
        assertEquals(invoices.size(), 2);
        final Invoice invoice = invoices.get(1);
        // Verify the invoice we picked is non zero
        assertEquals(invoice.getAmount().compareTo(BigDecimal.ZERO), 1);
        final InvoiceItem invoiceItem = invoice.getItems().get(0);
        // Verify the item we picked is non zero
        assertEquals(invoiceItem.getAmount().compareTo(BigDecimal.ZERO), 1);

        // Adjust partially the item
        final BigDecimal adjustedAmount = invoiceItem.getAmount().divide(BigDecimal.TEN, BigDecimal.ROUND_HALF_UP);
        final InvoiceItem adjustmentInvoiceItem = new InvoiceItem();
        adjustmentInvoiceItem.setAccountId(accountJson.getAccountId());
        adjustmentInvoiceItem.setInvoiceId(invoice.getInvoiceId());
        adjustmentInvoiceItem.setInvoiceItemId(invoiceItem.getInvoiceItemId());
        adjustmentInvoiceItem.setAmount(adjustedAmount);
        adjustmentInvoiceItem.setCurrency(invoice.getCurrency());
        invoiceApi.adjustInvoiceItem(invoice.getInvoiceId(), adjustmentInvoiceItem, null, NULL_PLUGIN_PROPERTIES, requestOptions);

        // Verify the new invoice balance
        final Invoice adjustedInvoice = invoiceApi.getInvoice(invoice.getInvoiceId(), requestOptions);
        final BigDecimal adjustedInvoiceBalance = invoice.getBalance().add(adjustedAmount.negate()).setScale(2, BigDecimal.ROUND_HALF_UP);
        assertEquals(adjustedInvoice.getBalance().compareTo(adjustedInvoiceBalance), 0, String.format("Adjusted invoice balance is %s, should be %s", adjustedInvoice.getBalance(), adjustedInvoiceBalance));
    }

    @Test(groups = "slow", description = "Can create an external charge")
    public void testExternalChargeOnNewInvoice() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final Invoices originalInvoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(originalInvoices.size(), 2);

        final UUID firstInvoiceItemId = originalInvoices.get(0).getItems().get(0).getInvoiceItemId();

        // Post an external charge
        final BigDecimal chargeAmount = BigDecimal.TEN;
        final InvoiceItem externalCharge = new InvoiceItem();
        externalCharge.setAccountId(accountJson.getAccountId());
        externalCharge.setAmount(chargeAmount);
        externalCharge.setCurrency(accountJson.getCurrency());
        externalCharge.setPlanName("SomePlan");
        externalCharge.setProductName("SomeProduct");
        externalCharge.setDescription(UUID.randomUUID().toString());
        externalCharge.setItemDetails("Item Details");
        externalCharge.setLinkedInvoiceItemId(firstInvoiceItemId);

        final LocalDate startDate = toJavaLocalDate(clock.getUTCToday());
        externalCharge.setStartDate(startDate);
        final LocalDate endDate = startDate.plusDays(10);
        externalCharge.setEndDate(endDate);

        final InvoiceItems itemsForCharge = new InvoiceItems();
        itemsForCharge.add(externalCharge);

        final List<InvoiceItem> createdExternalCharges = invoiceApi.createExternalCharges(accountJson.getAccountId(), itemsForCharge, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(createdExternalCharges.size(), 1);
        final Invoice invoiceWithItems = invoiceApi.getInvoice(createdExternalCharges.get(0).getInvoiceId(), false, AuditLevel.NONE, requestOptions);
        assertEquals(invoiceWithItems.getBalance().compareTo(chargeAmount), 0);
        assertEquals(invoiceWithItems.getItems().size(), 1);
        assertEquals(invoiceWithItems.getItems().get(0).getDescription(), externalCharge.getDescription());
        assertNull(invoiceWithItems.getItems().get(0).getBundleId());
        assertEquals(invoiceWithItems.getItems().get(0).getStartDate().compareTo(startDate), 0);
        assertEquals(invoiceWithItems.getItems().get(0).getEndDate().compareTo(endDate), 0);
        assertEquals(invoiceWithItems.getItems().get(0).getItemDetails(), "Item Details");
        assertEquals(invoiceWithItems.getItems().get(0).getLinkedInvoiceItemId(), firstInvoiceItemId);
        assertEquals(invoiceWithItems.getItems().get(0).getPlanName().compareTo("SomePlan"), 0);
        assertEquals(invoiceWithItems.getItems().get(0).getProductName().compareTo("SomeProduct"), 0);

        // Verify the total number of invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions).size(), 3);
    }

    @Test(groups = "slow", description = "Can create multiple external charges")
    public void testExternalCharges() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions).size(), 2);

        // Post an external charge
        final BigDecimal chargeAmount = BigDecimal.TEN;

        final InvoiceItems externalCharges = new InvoiceItems();

        // Does not pass currency to test on purpose that we will default to account currency
        final InvoiceItem externalCharge1 = new InvoiceItem();
        externalCharge1.setAccountId(accountJson.getAccountId());
        externalCharge1.setAmount(chargeAmount);
        externalCharge1.setDescription(UUID.randomUUID().toString());
        externalCharges.add(externalCharge1);

        final InvoiceItem externalCharge2 = new InvoiceItem();
        externalCharge2.setAccountId(accountJson.getAccountId());
        externalCharge2.setAmount(chargeAmount);
        externalCharge2.setCurrency(accountJson.getCurrency());
        externalCharge2.setDescription(UUID.randomUUID().toString());
        externalCharges.add(externalCharge2);

        final List<InvoiceItem> createdExternalCharges = invoiceApi.createExternalCharges(accountJson.getAccountId(), externalCharges, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(createdExternalCharges.size(), 2);
        assertEquals(createdExternalCharges.get(0).getCurrency(), accountJson.getCurrency());
        assertEquals(createdExternalCharges.get(1).getCurrency(), accountJson.getCurrency());

        // Verify the total number of invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions).size(), 3);
    }

    @Test(groups = "slow", description = "Can create multiple external charges with same invoice and external keys"/* , invocationCount = 10*/)
    public void testExternalChargesWithSameInvoice() throws Exception {
        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions).size(), 2);

        // Post an external charge
        final BigDecimal chargeAmount = BigDecimal.TEN;

        final InvoiceItems externalCharges = new InvoiceItems();

        // Does not pass currency to test on purpose that we will default to account currency
        final InvoiceItem externalCharge1 = new InvoiceItem();
        externalCharge1.setAccountId(accountJson.getAccountId());
        externalCharge1.setAmount(chargeAmount);
        externalCharge1.setDescription(UUID.randomUUID().toString());
        externalCharges.add(externalCharge1);

        final InvoiceItem externalCharge2 = new InvoiceItem();
        externalCharge2.setAccountId(accountJson.getAccountId());
        externalCharge2.setAmount(chargeAmount);
        externalCharge2.setCurrency(accountJson.getCurrency());
        externalCharge2.setDescription(UUID.randomUUID().toString());
        externalCharges.add(externalCharge2);

        final List<InvoiceItem> createdExternalCharges = invoiceApi.createExternalCharges(accountJson.getAccountId(), externalCharges, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(createdExternalCharges.size(), 2);
        assertEquals(createdExternalCharges.get(0).getCurrency(), accountJson.getCurrency());
        assertEquals(createdExternalCharges.get(1).getCurrency(), accountJson.getCurrency());
    }

    @Test(groups = "slow", description = "Can create an external charge for a bundle")
    public void testExternalChargeForBundleOnNewInvoice() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions).size(), 2);

        // Post an external charge
        final BigDecimal chargeAmount = BigDecimal.TEN;
        final UUID bundleId = UUID.randomUUID();
        final InvoiceItem externalCharge = new InvoiceItem();
        externalCharge.setAccountId(accountJson.getAccountId());
        externalCharge.setAmount(chargeAmount);
        externalCharge.setCurrency(accountJson.getCurrency());
        externalCharge.setBundleId(bundleId);
        final InvoiceItems input = new InvoiceItems();
        input.add(externalCharge);
        final List<InvoiceItem> createdExternalCharges = invoiceApi.createExternalCharges(accountJson.getAccountId(), input, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(createdExternalCharges.size(), 1);
        final Invoice invoiceWithItems = invoiceApi.getInvoice(createdExternalCharges.get(0).getInvoiceId(), null, AuditLevel.NONE, requestOptions);
        assertEquals(invoiceWithItems.getBalance().compareTo(chargeAmount), 0);
        assertEquals(invoiceWithItems.getItems().size(), 1);
        assertEquals(invoiceWithItems.getItems().get(0).getBundleId(), bundleId);

        // Verify the total number of invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions).size(), 3);
    }

    @Test(groups = "slow", description = "Can create tax items for a bundle")
    public void testAddTaxItemsOnNewInvoice() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions).size(), 2);

        // Post an external charge
        final BigDecimal taxAmount = BigDecimal.TEN;
        final UUID bundleId = UUID.randomUUID();
        final InvoiceItem taxItem = new InvoiceItem();
        taxItem.setAccountId(accountJson.getAccountId());
        taxItem.setAmount(taxAmount);
        taxItem.setCurrency(accountJson.getCurrency());
        taxItem.setBundleId(bundleId);
        final InvoiceItems input = new InvoiceItems();
        input.add(taxItem);
        final List<InvoiceItem> createdTaxItems = invoiceApi.createTaxItems(accountJson.getAccountId(), input, true, toJavaLocalDate(clock.getUTCToday()), NULL_PLUGIN_PROPERTIES, requestOptions);
        assertEquals(createdTaxItems.size(), 1);
        final Invoice invoiceWithItems = invoiceApi.getInvoice(createdTaxItems.get(0).getInvoiceId(), null, AuditLevel.NONE, requestOptions);
        assertEquals(invoiceWithItems.getBalance().compareTo(taxAmount), 0);
        assertEquals(invoiceWithItems.getItems().size(), 1);
        assertEquals(invoiceWithItems.getItems().get(0).getBundleId(), bundleId);
        assertEquals(invoiceWithItems.getItems().get(0).getItemType(), InvoiceItemType.TAX);

        // Verify the total number of invoices
        assertEquals(accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, null, requestOptions).size(), 3);
    }

    @Test(groups = "slow", description = "Can paginate and search through all invoices")
    public void testInvoicesPagination() throws Exception {
        createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        for (int i = 0; i < 3; i++) {
            callbackServlet.pushExpectedEvents(ExtBusEventType.INVOICE_CREATION, ExtBusEventType.INVOICE_PAYMENT_SUCCESS, ExtBusEventType.PAYMENT_SUCCESS);
            clock.addMonths(1);
            callbackServlet.assertListenerStatus();
        }

        Assert.assertEquals(invoiceApi.searchInvoices(URLEncoder.encode("_q=1&balance[gte]=0", StandardCharsets.UTF_8), requestOptions).size(), 5);
        Assert.assertEquals(invoiceApi.searchInvoices(URLEncoder.encode("_q=1&balance[neq]=0", StandardCharsets.UTF_8), requestOptions).size(), 0);

        final Invoices allInvoices = invoiceApi.getInvoices(requestOptions);
        Assert.assertEquals(allInvoices.size(), 5);

        for (final Invoice invoice : allInvoices) {
            Assert.assertEquals(invoiceApi.searchInvoices(invoice.getInvoiceId().toString(), requestOptions).size(), 1);
            Assert.assertEquals(invoiceApi.searchInvoices(invoice.getAccountId().toString(), requestOptions).size(), 5);
            Assert.assertEquals(invoiceApi.searchInvoices(invoice.getInvoiceNumber().toString(), requestOptions).size(), 1);
            Assert.assertEquals(invoiceApi.searchInvoices(invoice.getCurrency().toString(), requestOptions).size(), 5);
        }

        Invoices page = invoiceApi.getInvoices(0L, 1L, AuditLevel.NONE, requestOptions);
        for (int i = 0; i < 5; i++) {
            Assert.assertNotNull(page);
            Assert.assertEquals(page.size(), 1);
            Assert.assertEquals(page.get(0), allInvoices.get(i));
            page = page.getNext();
        }
        Assert.assertNull(page);
    }

    @Test(groups = "slow", description = "Can add a credit to a new invoice")
    public void testCreateCreditInvoiceAndMoveStatus() throws Exception {

        final Account account = createAccountWithDefaultPaymentMethod();

        final BigDecimal creditAmount = BigDecimal.TEN;
        final InvoiceItem credit = new InvoiceItem();
        credit.setAccountId(account.getAccountId());
        credit.setInvoiceId(null);
        credit.setAmount(creditAmount);

        InvoiceItems credits = new InvoiceItems();
        credits.add(credit);
        final List<InvoiceItem> creditJsons = creditApi.createCredits(credits, toJavaLocalDate(clock.getUTCToday()), false, NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertEquals(creditJsons.size(), 1);

        Invoice invoice = invoiceApi.getInvoice(creditJsons.get(0).getInvoiceId(), requestOptions);
        Assert.assertEquals(invoice.getStatus(), InvoiceStatus.DRAFT);

        invoiceApi.commitInvoice(invoice.getInvoiceId(), requestOptions);

        invoice = invoiceApi.getInvoice(creditJsons.get(0).getInvoiceId(), requestOptions);
        Assert.assertEquals(invoice.getStatus(), InvoiceStatus.COMMITTED);
    }

    @Test(groups = "slow", description = "Can create a migration invoice")
    public void testInvoiceMigration() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final List<Invoice> invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, true, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(invoices.size(), 2);

        // Migrate an invoice with one external charge
        final BigDecimal chargeAmount = BigDecimal.TEN;
        final InvoiceItem externalCharge = new InvoiceItem();
        externalCharge.setStartDate(LocalDate.now());
        externalCharge.setAccountId(accountJson.getAccountId());
        externalCharge.setAmount(chargeAmount);
        externalCharge.setItemType(InvoiceItemType.EXTERNAL_CHARGE);
        externalCharge.setCurrency(accountJson.getCurrency());
        final InvoiceItems inputInvoice = new InvoiceItems();
        inputInvoice.add(externalCharge);
        final Account accountWithBalance = accountApi.getAccount(accountJson.getAccountId(), true, true, AuditLevel.NONE, requestOptions);

        final Map<String, Collection<String>> queryFollowParams = new LinkedHashMap<>(requestOptions.getQueryParamsForFollow());
        queryFollowParams.put(JaxrsResource.QUERY_INVOICE_WITH_ITEMS, List.of("true"));

        final Invoice migrationInvoice = invoiceApi.createMigrationInvoice(accountJson.getAccountId(), inputInvoice, null, requestOptions.extend().withQueryParamsForFollow(queryFollowParams).build());
        assertEquals(migrationInvoice.getBalance(), BigDecimal.ZERO);
        assertEquals(migrationInvoice.getItems().size(), 1);
        assertEquals(migrationInvoice.getItems().get(0).getAmount().compareTo(chargeAmount), 0);
        assertEquals(migrationInvoice.getItems().get(0).getCurrency(), accountJson.getCurrency());

        final List<Invoice> invoicesWithMigration = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, true, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(invoicesWithMigration.size(), 3);

        final Account accountWithBalanceAfterMigration = accountApi.getAccount(accountJson.getAccountId(), true, true, AuditLevel.NONE, requestOptions);
        assertEquals(accountWithBalanceAfterMigration.getAccountBalance().compareTo(accountWithBalance.getAccountBalance()), 0);
    }

    @Test(groups = "slow", description = "Can transfer credit to parent account")
    public void testInvoiceTransferCreditToParentAccount() throws Exception {
        final Account parentAccount = createAccount();
        final Account childAccount = createAccount(parentAccount.getAccountId());

        final BigDecimal creditAmount = BigDecimal.TEN;
        final InvoiceItem credit = new InvoiceItem();
        credit.setAccountId(childAccount.getAccountId());
        credit.setInvoiceId(null);
        credit.setAmount(creditAmount);

        // insert credit to child account
        InvoiceItems credits = new InvoiceItems();
        credits.add(credit);
        final List<InvoiceItem> creditJsons = creditApi.createCredits(credits, toJavaLocalDate(clock.getUTCToday()), true, NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertEquals(creditJsons.size(), 1);

        Invoices childInvoices = accountApi.getInvoicesForAccount(childAccount.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(childInvoices.size(), 1);
        Assert.assertEquals(childInvoices.get(0).getCreditAdj().compareTo(BigDecimal.TEN), 0);

        Invoices parentInvoices = accountApi.getInvoicesForAccount(parentAccount.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(parentInvoices.size(), 0);

        // transfer credit to parent account
        accountApi.transferChildCreditToParent(childAccount.getAccountId(), requestOptions);

        childInvoices = accountApi.getInvoicesForAccount(childAccount.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(childInvoices.size(), 2);
        Assert.assertEquals(childInvoices.get(1).getCreditAdj().compareTo(BigDecimal.TEN.negate()), 0);

        parentInvoices = accountApi.getInvoicesForAccount(parentAccount.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(parentInvoices.size(), 1);
        Assert.assertEquals(parentInvoices.get(0).getCreditAdj().compareTo(BigDecimal.TEN), 0);
    }

    @Test(groups = "slow", description = "Fail to transfer credit from an account without parent account",
            expectedExceptions = KillBillClientException.class, expectedExceptionsMessageRegExp = ".* does not have a Parent Account associated")
    public void testInvoiceTransferCreditAccountNoParent() throws Exception {
        final Account account = createAccount();

        // transfer credit to parent account
        accountApi.transferChildCreditToParent(account.getAccountId(), requestOptions);

    }

    @Test(groups = "slow", description = "Fail to transfer credit from an account without parent account",
            expectedExceptions = KillBillClientException.class, expectedExceptionsMessageRegExp = ".* does not have credit")
    public void testInvoiceTransferCreditAccountNoCredit() throws Exception {
        final Account parentAccount = createAccount();
        final Account childAccount = createAccount(parentAccount.getAccountId());

        // transfer credit to parent account
        accountApi.transferChildCreditToParent(childAccount.getAccountId(), requestOptions);

    }

    @Test(groups = "slow", description = "Can search and retrieve parent and children invoices with and without children items")
    public void testParentInvoiceWithChildItems() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2012, 4, 25, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        final Account parentAccount = createAccount();
        final Account childAccount1 = createAccount(parentAccount.getAccountId());
        final Account childAccount2 = createAccount(parentAccount.getAccountId());
        final Account childAccount3 = createAccount(parentAccount.getAccountId());

        // Add a bundle, subscription and move the clock to get the first invoice
        createSubscription(childAccount1.getAccountId(), UUID.randomUUID().toString(), "Shotgun",
                           ProductCategory.BASE, BillingPeriod.MONTHLY);
        createSubscription(childAccount2.getAccountId(), UUID.randomUUID().toString(), "Pistol",
                           ProductCategory.BASE, BillingPeriod.MONTHLY);
        createSubscription(childAccount3.getAccountId(), UUID.randomUUID().toString(), "Shotgun",
                           ProductCategory.BASE, BillingPeriod.MONTHLY);

        callbackServlet.pushExpectedEvents(ExtBusEventType.SUBSCRIPTION_PHASE,
                                           ExtBusEventType.SUBSCRIPTION_PHASE,
                                           ExtBusEventType.SUBSCRIPTION_PHASE,
                                           ExtBusEventType.INVOICE_CREATION,
                                           ExtBusEventType.INVOICE_CREATION,
                                           ExtBusEventType.INVOICE_CREATION,
                                           ExtBusEventType.INVOICE_CREATION);
        clock.addDays(32);
        callbackServlet.assertListenerStatus();

        final List<Invoice> child1Invoices = accountApi.getInvoicesForAccount(childAccount1.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        final List<Invoice> child2Invoices = accountApi.getInvoicesForAccount(childAccount2.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        final List<Invoice> child3Invoices = accountApi.getInvoicesForAccount(childAccount3.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);

        assertEquals(child1Invoices.size(), 2);
        final Invoice child1RecurringInvoice = child1Invoices.get(1);
        final InvoiceItem child1RecurringInvoiceItem = child1RecurringInvoice.getItems().get(0);
        final InvoiceItem child2RecurringInvoiceItem = child2Invoices.get(1).getItems().get(0);
        final InvoiceItem child3RecurringInvoiceItem = child3Invoices.get(1).getItems().get(0);

        final List<Invoice> parentInvoices = accountApi.getInvoicesForAccount(parentAccount.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(parentInvoices.size(), 2);

        // check parent invoice with child invoice items and no adjustments
        // parameters: withItems = true, withChildrenItems = true
        Invoice parentInvoiceWithChildItems = invoiceApi.getInvoice(parentInvoices.get(1).getInvoiceId(), true, AuditLevel.NONE, requestOptions);
        assertEquals(parentInvoiceWithChildItems.getItems().size(), 3);
        assertEquals(parentInvoiceWithChildItems.getItems().get(0).getChildItems().size(), 1);
        assertEquals(parentInvoiceWithChildItems.getItems().get(1).getChildItems().size(), 1);
        assertEquals(parentInvoiceWithChildItems.getItems().get(2).getChildItems().size(), 1);

        // add an item adjustment
        final InvoiceItem adjustmentInvoiceItem = new InvoiceItem();
        adjustmentInvoiceItem.setAccountId(childAccount1.getAccountId());
        adjustmentInvoiceItem.setInvoiceId(child1RecurringInvoice.getInvoiceId());
        adjustmentInvoiceItem.setInvoiceItemId(child1RecurringInvoiceItem.getInvoiceItemId());
        adjustmentInvoiceItem.setAmount(BigDecimal.TEN);
        adjustmentInvoiceItem.setCurrency(child1RecurringInvoiceItem.getCurrency());
        final Invoice invoiceAdjustment = invoiceApi.adjustInvoiceItem(child1RecurringInvoice.getInvoiceId(), adjustmentInvoiceItem, null, NULL_PLUGIN_PROPERTIES, requestOptions);
        final InvoiceItem child1AdjInvoiceItem = invoiceApi.getInvoice(invoiceAdjustment.getInvoiceId(), true, AuditLevel.NONE, requestOptions).getItems().get(1);

        // check parent invoice with child invoice items and adjustments
        // parameters: withItems = true, withChildrenItems = true
        parentInvoiceWithChildItems = invoiceApi.getInvoice(parentInvoices.get(1).getInvoiceId(), true, AuditLevel.NONE, requestOptions);
        assertEquals(parentInvoiceWithChildItems.getItems().size(), 3);
        assertEquals(parentInvoiceWithChildItems.getItems().get(0).getChildItems().size(), 2);
        assertEquals(parentInvoiceWithChildItems.getItems().get(1).getChildItems().size(), 1);
        assertEquals(parentInvoiceWithChildItems.getItems().get(2).getChildItems().size(), 1);

        final InvoiceItem child1InvoiceItemFromParent = parentInvoiceWithChildItems.getItems().get(0).getChildItems().get(0);
        final InvoiceItem child1AdjInvoiceItemFromParent = parentInvoiceWithChildItems.getItems().get(0).getChildItems().get(1);
        final InvoiceItem child2InvoiceItemFromParent = parentInvoiceWithChildItems.getItems().get(1).getChildItems().get(0);
        final InvoiceItem child3InvoiceItemFromParent = parentInvoiceWithChildItems.getItems().get(2).getChildItems().get(0);

        // check children items for each PARENT_SUMMARY item
        assertTrue(child1InvoiceItemFromParent.equals(child1RecurringInvoiceItem));
        assertTrue(child1AdjInvoiceItemFromParent.equals(child1AdjInvoiceItem));
        assertTrue(child2InvoiceItemFromParent.equals(child2RecurringInvoiceItem));
        assertTrue(child3InvoiceItemFromParent.equals(child3RecurringInvoiceItem));

        // check parent invoice without child invoice items
        parentInvoiceWithChildItems = invoiceApi.getInvoice(parentInvoices.get(1).getInvoiceId(), false, AuditLevel.NONE, requestOptions);
        assertEquals(parentInvoiceWithChildItems.getItems().size(), 3);
        assertNull(parentInvoiceWithChildItems.getItems().get(0).getChildItems());
        assertNull(parentInvoiceWithChildItems.getItems().get(1).getChildItems());
        assertNull(parentInvoiceWithChildItems.getItems().get(2).getChildItems());

        // check parent invoice without items but with child invoice items and adjustment. Should return items anyway.
        // parameters: withItems = false, withChildrenItems = true
        parentInvoiceWithChildItems = invoiceApi.getInvoice(parentInvoices.get(1).getInvoiceId(), true, AuditLevel.NONE, requestOptions);
        assertEquals(parentInvoiceWithChildItems.getItems().size(), 3);
        assertEquals(parentInvoiceWithChildItems.getItems().get(0).getChildItems().size(), 2);
        assertEquals(parentInvoiceWithChildItems.getItems().get(1).getChildItems().size(), 1);
        assertEquals(parentInvoiceWithChildItems.getItems().get(2).getChildItems().size(), 1);
    }

    @Test(groups = "slow", description = "Can get tags")
    public void testGetTags() throws Exception {
        final Account accountJson = createAccountNoPMBundleAndSubscriptionAndWaitForFirstInvoice();

        // Get the invoices
        final Invoices originalInvoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(originalInvoices.size(), 2);
        final UUID invoiceId = originalInvoices.get(0).getInvoiceId();

        invoiceApi.createInvoiceTags(invoiceId, List.of(ControlTagType.WRITTEN_OFF.getId()), requestOptions);

        final Tags tagsWithAudit = invoiceApi.getInvoiceTags(invoiceId, false, AuditLevel.FULL, requestOptions);
        Assert.assertEquals(tagsWithAudit.size(), 1);
        Assert.assertEquals(tagsWithAudit.get(0).getAuditLogs().size(), 1);

        final Tags tagsNoAudit = invoiceApi.getInvoiceTags(invoiceId, false, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(tagsNoAudit.size(), 1);
        Assert.assertEquals(tagsNoAudit.get(0).getTagId(), tagsWithAudit.get(0).getTagId());
        Assert.assertEquals(tagsNoAudit.get(0).getAuditLogs().size(), 0);
    }

    @Test(groups = "slow", description = "Test invoice grouping api")
    public void testInvoiceGroupApi() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2022, 5, 5, 0, 3, 42, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());

        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final Invoices accountInvoices1 = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(accountInvoices1.size(), 2);

        // Follow location to return the list of invoices
        final Invoices invoices2 = invoiceApi.createFutureInvoiceGroup(accountJson.getAccountId(),
                                                                       LocalDate.of(2022, 7, 4),
                                                                       NULL_PLUGIN_PROPERTIES,
                                                                       requestOptions.extend()
                                                                                     .withQueryParamsForFollow(Map.of(JaxrsResource.QUERY_ACCOUNT_ID, List.of(accountJson.getAccountId().toString())))
                                                                                     .withFollowLocation(true).build());
        // We expect only one invoice as there is no grouping plugin
        assertEquals(invoices2.size(), 1);

        // Do it again for following month but without any follow up
        invoiceApi.createFutureInvoiceGroup(accountJson.getAccountId(), LocalDate.of(2022, 8, 4), NULL_PLUGIN_PROPERTIES, requestOptions);

        final Invoices accountInvoices2 = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        assertEquals(accountInvoices2.size(), 4);
    }

    @Test(groups = "slow")
    public void testKB_REUSE_DRAFT_INVOICING_ID() throws Exception {
        final Account accountJson = createAccount();
        assertNotNull(accountJson);

        // AUTO_INVOICING_OFF
        callbackServlet.pushExpectedEvents(ExtBusEventType.TAG_CREATION);
        final Tags tags = accountApi.createAccountTags(accountJson.getAccountId(), List.of(new UUID(0L, 2L)), requestOptions);
        assertEquals(tags.get(0).getTagDefinitionName(), "AUTO_INVOICING_OFF");
        callbackServlet.assertListenerStatus();

        // Create draft invoice for account
        final BigDecimal creditAmount = BigDecimal.TEN;
        final InvoiceItem credit = new InvoiceItem();
        credit.setAccountId(accountJson.getAccountId());
        credit.setInvoiceId(null);
        credit.setAmount(creditAmount);

        InvoiceItems credits = new InvoiceItems();
        credits.add(credit);
        final List<InvoiceItem> creditJsons = creditApi.createCredits(credits, toJavaLocalDate(clock.getUTCToday()), false, NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertEquals(creditJsons.size(), 1);
        final UUID invoiceId = creditJsons.get(0).getInvoiceId();

        // Create a subscription with no trial plan
        final Subscription input = new Subscription();
        input.setAccountId(accountJson.getAccountId());
        input.setProductName("Blowdart");
        input.setProductCategory(ProductCategory.BASE);
        input.setBillingPeriod(BillingPeriod.MONTHLY);
        input.setPriceList("notrial");

        callbackServlet.pushExpectedEvents(ExtBusEventType.ACCOUNT_CHANGE, /* BCD Update */
                                           ExtBusEventType.SUBSCRIPTION_CREATION,
                                           ExtBusEventType.SUBSCRIPTION_CREATION,
                                           ExtBusEventType.ENTITLEMENT_CREATION); // Note that the BCD isn't set
        final Subscription subscriptionJson = subscriptionApi.createSubscription(input,
                                                                                 (LocalDate) null,
                                                                                 (LocalDate) null,
                                                                                 false,
                                                                                 false,
                                                                                 false,
                                                                                 true,
                                                                                 DEFAULT_WAIT_COMPLETION_TIMEOUT_SEC,
                                                                                 NULL_PLUGIN_PROPERTIES,
                                                                                 requestOptions);
        assertNotNull(subscriptionJson);
        callbackServlet.assertListenerStatus();

        final LocalDate futureDate = toJavaLocalDate(clock.getUTCToday());
        final Map<String, String> properties = new HashMap<>();
        properties.put("KB_REUSE_DRAFT_INVOICING_ID", invoiceId.toString());

        callbackServlet.pushExpectedEvents(ExtBusEventType.INVOICE_CREATION,
                                           ExtBusEventType.INVOICE_ADJUSTMENT,
                                           ExtBusEventType.INVOICE_PAYMENT_FAILED);
        final Invoice invoice = invoiceApi.createFutureInvoice(accountJson.getAccountId(), futureDate, properties, requestOptions);
        callbackServlet.assertListenerStatus();

        assertEquals(invoice.getAmount(), new BigDecimal("19.95"));
        // CREDIT_ADJ -10, CBA_ADJ +10 -> CBA generation from initial credit call on the Draft invoice
        // RECURRING 29.95, CBA_ADJ -10 -> RECURRING and CBA use from invoice run (on the same invoice)
        assertEquals(invoice.getItems().size(), 4);

        callbackServlet.assertListenerStatus();
    }


    @Test(groups = "slow", description = "retrieve account invoices")
    public void testGetAccountInvoices() throws Exception {
        final Account account = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        for (int i = 0; i < 3; i++) {
            callbackServlet.pushExpectedEvents(ExtBusEventType.INVOICE_CREATION, ExtBusEventType.INVOICE_PAYMENT_SUCCESS, ExtBusEventType.PAYMENT_SUCCESS);
            clock.addMonths(1);
            callbackServlet.assertListenerStatus();
        }

        //without pagination and with invoice components
        Invoices invoices = accountApi.getInvoicesForAccount(account.getAccountId(), null, null, true, false, true, true, null, AuditLevel.NONE, requestOptions);
        assertEquals(invoices.size(), 5);

        //retrieve last invoice and verify that it contains invoice items
        Invoice invoice = invoices.get(4);
        Assert.assertNotNull(invoice.getItems());
        Assert.assertEquals(invoice.getItems().size(), 1);

        //without pagination and without invoice components
        invoices = accountApi.getInvoicesForAccount(account.getAccountId(), null, null, true, false, true, false, null, AuditLevel.NONE, requestOptions);
        assertEquals(invoices.size(), 5);

        //retrieve last invoice and verify that it does not contain invoice items
        invoice = invoices.get(4);
        Assert.assertNotNull(invoice.getItems());
        Assert.assertEquals(invoice.getItems().size(), 0);

        //with pagination and default limit and offset
        Invoices page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), requestOptions);
        Assert.assertNotNull(page);
        Assert.assertEquals(page.size(), 5);
        Assert.assertNull(page.getNext());

        //with pagination, various limits and offsets
        page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), 0L, 10L, AuditLevel.NONE, requestOptions);
        Assert.assertNotNull(page);
        Assert.assertEquals(page.size(), 5);
        Assert.assertNull(page.getNext());

        page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), 0L, 2L, AuditLevel.NONE, requestOptions);
        Assert.assertNotNull(page);
        Assert.assertEquals(page.size(), 2);
        Assert.assertNotNull(page.getNext());

        //with pagination - fetch each invoice in a single page
        page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), 0L, 1L, AuditLevel.NONE, requestOptions);
        for (int i = 0; i < 5; i++) {
            Assert.assertNotNull(page);
            Assert.assertEquals(page.size(), 1);
            page = page.getNext();
        }
        Assert.assertNull(page);

        //with pagination, without invoice components: invoices are shallow
        page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), 0L, 2L, AuditLevel.NONE, requestOptions);
        Assert.assertEquals(page.size(), 2);
        for (final Invoice shallowInvoice : page) {
            Assert.assertTrue(shallowInvoice.getItems().isEmpty());
        }

        //with pagination and invoice components: amount, balance and items are populated, and the option is preserved when following the next page
        final Map<String, Collection<String>> queryParams = new LinkedHashMap<>();
        queryParams.put("includeInvoiceComponents", List.of("true"));
        final org.killbill.billing.client.RequestOptions withComponentsOptions = requestOptions.extend().withQueryParams(queryParams).build();
        page = accountApi.getInvoicesForAccountPaginated(account.getAccountId(), 0L, 2L, AuditLevel.NONE, withComponentsOptions);
        int nbInvoicesChecked = 0;
        while (page != null) {
            Assert.assertFalse(page.isEmpty());
            for (final Invoice paginatedInvoice : page) {
                final Invoice expected = invoices.stream()
                                                 .filter(i -> i.getInvoiceId().equals(paginatedInvoice.getInvoiceId()))
                                                 .findFirst()
                                                 .orElseThrow();
                final Invoice withComponents = invoiceApi.getInvoice(paginatedInvoice.getInvoiceId(), true, AuditLevel.NONE, requestOptions);
                Assert.assertFalse(paginatedInvoice.getItems().isEmpty());
                Assert.assertEquals(paginatedInvoice.getItems().size(), withComponents.getItems().size());
                Assert.assertEquals(paginatedInvoice.getAmount().compareTo(withComponents.getAmount()), 0);
                Assert.assertEquals(paginatedInvoice.getBalance().compareTo(withComponents.getBalance()), 0);
                Assert.assertEquals(paginatedInvoice.getInvoiceNumber(), expected.getInvoiceNumber());
                nbInvoicesChecked++;
            }
            page = page.getNext();
        }
        Assert.assertEquals(nbInvoicesChecked, 5);
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/1340")
    public void testInvoiceDryRunStartBilling() throws Exception {

        final Account account = createAccount();

        //START_BILLING with planName - works as expected
        final LocalDate targetDate = null;
        InvoiceDryRun dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.START_BILLING);
        dryRunArg.setPlanName("pistol-monthly");

        Invoice invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertNotNull(invoice);

        assertEquals(invoice.getItems().size(), 1);
        InvoiceItem invoiceItem = invoice.getItems().get(0);
        assertEquals(invoiceItem.getProductName(), "Pistol");

        //START_BILLING with productName, billingPeriod, category - works as expected
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.START_BILLING);
        dryRunArg.setProductName("Pistol");
        dryRunArg.setBillingPeriod(BillingPeriod.MONTHLY);
        dryRunArg.setProductCategory(ProductCategory.BASE);

        invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);

        Assert.assertNotNull(invoice);
        assertEquals(invoice.getItems().size(), 1);
        invoiceItem = invoice.getItems().get(0);
        assertEquals(invoiceItem.getProductName(), "Pistol");

        //START_BILLING with planName and productName - causes exception
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.START_BILLING);
        dryRunArg.setPlanName("pistol-monthly");
        dryRunArg.setProductName("pistol");

        try {
            invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        } catch (final KillBillClientException e) {
            Assert.assertEquals(e.getMessage(), "DryRun subscription productName should not be set when planName is specified");
        }
    }    
    
    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/1340")
    public void testInvoiceDryRunChangePlan() throws Exception {

        final Account account = createAccountNoPMBundleAndSubscription(); // create account with subscription to shotgun-monthly plan
        final Subscription subscription = accountApi.getAccountBundles(account.getAccountId(), null, null, requestOptions).get(0).getSubscriptions().get(0);

        //CHANGE with planName, no subscriptionId/BundleId specified, causes exception
        final LocalDate targetDate = null;
        InvoiceDryRun dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.CHANGE);
        dryRunArg.setPlanName("pistol-monthly");
        Invoice invoice;
        try {
            invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        } catch (final KillBillClientException e) {
            Assert.assertEquals(e.getMessage(), "DryRun subscriptionID should be specified");
        }

        //CHANGE with planName, subscriptionId, bundleId - works as expected
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.CHANGE);
        dryRunArg.setSubscriptionId(subscription.getSubscriptionId());
        dryRunArg.setBundleId(subscription.getBundleId());
        dryRunArg.setPlanName("pistol-monthly");

        invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);

        Assert.assertNotNull(invoice);
        assertEquals(invoice.getItems().size(), 1);
        InvoiceItem invoiceItem = invoice.getItems().get(0);
        assertEquals(invoiceItem.getProductName(), "Pistol");

        //CHANGE with productName, billingPeriod, category, subscriptionId, bundleId - works as expected
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.CHANGE);
        dryRunArg.setSubscriptionId(subscription.getSubscriptionId());
        dryRunArg.setBundleId(subscription.getBundleId());
        dryRunArg.setProductName("Pistol");
        dryRunArg.setBillingPeriod(BillingPeriod.MONTHLY);
        dryRunArg.setProductCategory(ProductCategory.BASE);

        invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);

        Assert.assertNotNull(invoice);
        assertEquals(invoice.getItems().size(), 1);
        invoiceItem = invoice.getItems().get(0);
        assertEquals(invoiceItem.getProductName(), "Pistol");

        //CHANGE with planName and productName - causes exception
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.CHANGE);
        dryRunArg.setSubscriptionId(subscription.getSubscriptionId());
        dryRunArg.setBundleId(subscription.getBundleId());
        dryRunArg.setProductName("Pistol");
        dryRunArg.setBillingPeriod(BillingPeriod.MONTHLY);
        dryRunArg.setProductCategory(ProductCategory.BASE);
        dryRunArg.setPlanName("pistol-monthly");

        try {
            invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        } catch (final KillBillClientException e) {
            Assert.assertEquals(e.getMessage(), "DryRun subscription productName should not be set when planName is specified");
        }
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/1340")
    public void testInvoiceDryRunStopBilling() throws Exception {

        final LocalDate initialDate = LocalDate.of(2012, 4, 25);
        clock.setDay(toJodaLocalDate(initialDate));

        final Account account = createAccountNoPMBundleAndSubscription(); // create account with subscription to shotgun-monthly plan
        final Subscription subscription = accountApi.getAccountBundles(account.getAccountId(), null, null, requestOptions).get(0).getSubscriptions().get(0);

        //STOP_BILLING, no subscriptionId/BundleId specified - causes exception
        final LocalDate targetDate = null;
        InvoiceDryRun dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.STOP_BILLING);
        Invoice invoice;
        try {
            invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        } catch (final KillBillClientException e) {
            Assert.assertEquals(e.getMessage(), "DryRun subscriptionID should be specified");
        }

        //STOP_BILLING with subscriptionId, bundleId specified, works as expected
        dryRunArg = new InvoiceDryRun();
        dryRunArg.setDryRunType(DryRunType.SUBSCRIPTION_ACTION);
        dryRunArg.setDryRunAction(SubscriptionEventType.STOP_BILLING);
        dryRunArg.setSubscriptionId(subscription.getSubscriptionId());
        dryRunArg.setBundleId(subscription.getBundleId());
        dryRunArg.setPlanName("pistol-monthly"); // not required but does not matter if this is specified
        invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);

        Assert.assertNull(invoice); // no invoice since subscription is in TRIAL phase

        callbackServlet.pushExpectedEvents(ExtBusEventType.SUBSCRIPTION_PHASE, ExtBusEventType.INVOICE_CREATION);
        clock.addMonths(1);
        callbackServlet.assertListenerStatus();

        invoice = invoiceApi.generateDryRunInvoice(dryRunArg, account.getAccountId(), targetDate, NULL_PLUGIN_PROPERTIES, requestOptions);
        Assert.assertNotNull(invoice);
        assertEquals(invoice.getItems().size(), 2);
        final InvoiceItem item = invoice.getItems().get(0);
    }

    @Test(groups = "slow")
    public void testManualPayInvoiceTemplateRoutes() throws Exception {
        final String path = "/1.0/kb/invoices/manualPayTemplate";
        final String template = "<html>Manual pay template</html>";
        final RequestOptions htmlOptions = requestOptions.extend()
                                                        .withHeader(KillBillHttpClient.HTTP_HEADER_ACCEPT, "text/html")
                                                        .withHeader(KillBillHttpClient.HTTP_HEADER_CONTENT_TYPE, "text/html")
                                                        .build();

        assertNull(killBillHttpClient.doGet(path, htmlOptions));
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE);
        killBillHttpClient.doPost(path, template, htmlOptions);
        callbackServlet.assertListenerStatus();

        final HttpResponse<InputStream> response = killBillHttpClient.doGet(path, htmlOptions);
        assertEquals(response.statusCode(), 200);
        assertEquals(new String(response.body().readAllBytes(), StandardCharsets.UTF_8), template);

        final HttpResponse<InputStream> legacyResponse = killBillHttpClient.doGet(path + "/en_US", htmlOptions);
        assertEquals(legacyResponse.statusCode(), 200);
        assertEquals(new String(legacyResponse.body().readAllBytes(), StandardCharsets.UTF_8), template);
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/2283")
    public void testHTMLInvoiceGenerationLegacyTemplate() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE);
        final String template = getResourceBodyString("org/killbill/billing/server/templates/HtmlInvoiceTemplate-legacy.mustache");
        invoiceApi.uploadInvoiceTemplate(template, requestOptions);
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE);
        //  There is an error with the following due to the issue reported in https://github.com/killbill/killbill/issues/1581, hence the tenantApi.insertUserKeyValue is used to upload the translation
        // invoiceApi.uploadInvoiceTranslation("en_GB", translations, requestOptions);
        tenantApi.insertUserKeyValue("INVOICE_TRANSLATION_fr", getResourceBodyString("org/killbill/billing/server/templates/InvoiceTranslations_legacy_fr.properties"), requestOptions);

       final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        final Invoice invoiceJson = invoices.get(0);
        final String htmlInvoice = invoiceApi.getInvoiceAsHTML(invoiceJson.getInvoiceId(), requestOptions);
        Assert.assertTrue(htmlInvoice.contains("logo.png")); //logo is URL and not base64 encoded
        Assert.assertTrue(htmlInvoice.contains("Killbill, Inc.")); //company name from legacy translation file
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/2283")
    public void testHTMLInvoiceGenerationDefaultTemplate() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE);
        //template not explicitly uploaded - default is used
        tenantApi.insertUserKeyValue(TenantKey.COMPANY_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/companyInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.INVOICE_TEMPLATE_BRAND_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/invoiceTemplateBrandInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.LOGO_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/logoInfo.json"), requestOptions);
        callbackServlet.assertListenerStatus();
        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        final Invoice invoiceJson = invoices.get(0);
        final String htmlInvoice = invoiceApi.getInvoiceAsHTML(invoiceJson.getInvoiceId(), requestOptions);
        Assert.assertFalse(htmlInvoice.contains("logo.png"));
        Assert.assertTrue(htmlInvoice.contains("CloudSprout"));
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/2283")
    public void testHTMLInvoiceGenerationTemplateWithBranding() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE, ExtBusEventType.TENANT_CONFIG_CHANGE);
        final String template = getResourceBodyString("org/killbill/billing/server/templates/HtmlInvoiceTemplate-with-branding.mustache");
        invoiceApi.uploadInvoiceTemplate(template, requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.COMPANY_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/companyInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.INVOICE_TEMPLATE_BRAND_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/invoiceTemplateBrandInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.LOGO_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/logoInfo.json"), requestOptions);
        callbackServlet.assertListenerStatus();
        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice();

        final Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        final Invoice invoiceJson = invoices.get(0);
        final String htmlInvoice = invoiceApi.getInvoiceAsHTML(invoiceJson.getInvoiceId(), requestOptions);
        Assert.assertFalse(htmlInvoice.contains("logo.png"));
        Assert.assertTrue(htmlInvoice.contains("CloudSprout"));
    }

    @Test(groups = "slow", description = "https://github.com/killbill/killbill/issues/2304")
    public void testHTMLInvoiceGenerationLanguageOnlyTranslation() throws Exception {
        final ZonedDateTime initialDate = ZonedDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneId.systemDefault());
        clock.setDeltaFromReality(initialDate.toInstant().toEpochMilli() - clock.getUTCNow().getMillis());
        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE, ExtBusEventType.TENANT_CONFIG_CHANGE);
        invoiceApi.uploadInvoiceTemplate(getResourceBodyString("org/killbill/billing/server/templates/HtmlInvoiceTemplate-with-branding.mustache"), requestOptions);

        callbackServlet.pushExpectedEvents(ExtBusEventType.TENANT_CONFIG_CHANGE);
        //  There is an error with the following due to the issue reported in https://github.com/killbill/killbill/issues/1581, hence the tenantApi.insertUserKeyValue is used to upload the translation
        // invoiceApi.uploadInvoiceTranslation("en_GB", translations, requestOptions);
        tenantApi.insertUserKeyValue("INVOICE_TRANSLATION_fr", getResourceBodyString("org/killbill/billing/server/templates/InvoiceTranslations_fr.properties"), requestOptions);

        tenantApi.insertUserKeyValue(TenantKey.COMPANY_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/companyInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.INVOICE_TEMPLATE_BRAND_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/invoiceTemplateBrandInfo.json"), requestOptions);
        tenantApi.insertUserKeyValue(TenantKey.LOGO_INFO.name(), getResourceBodyString("org/killbill/billing/server/templates/logoInfo.json"), requestOptions);
        callbackServlet.assertListenerStatus();

        final Account accountJson = createAccountWithPMBundleAndSubscriptionAndWaitForFirstInvoice("Shotgun", true, true, "fr_FR");

        final Invoices invoices = accountApi.getInvoicesForAccount(accountJson.getAccountId(), null, null, false, false, false, true, null, AuditLevel.FULL, requestOptions);
        final Invoice invoiceJson = invoices.get(0);
        final String htmlInvoice = invoiceApi.getInvoiceAsHTML(invoiceJson.getInvoiceId(), requestOptions);
        Assert.assertFalse(htmlInvoice.contains("logo.png"));
        Assert.assertTrue(htmlInvoice.contains("CloudSprout"));
        Assert.assertTrue(htmlInvoice.contains("Facture"));
    }

    
}
