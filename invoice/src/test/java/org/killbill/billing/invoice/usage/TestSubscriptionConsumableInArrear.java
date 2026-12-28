/*
 * Copyright 2014-2016 Groupon, Inc
 * Copyright 2014-2016 The Billing Project, LLC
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

package org.killbill.billing.invoice.usage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.joda.time.LocalTime;
import org.killbill.billing.catalog.DefaultTier;
import org.killbill.billing.catalog.DefaultTieredBlock;
import org.killbill.billing.catalog.api.BillingPeriod;
import org.killbill.billing.catalog.api.TierBlockPolicy;
import org.killbill.billing.catalog.api.Usage;
import org.killbill.billing.invoice.api.InvoiceItem;
import org.killbill.billing.invoice.generator.InvoiceItemGenerator.InvoiceItemGeneratorLogger;
import org.killbill.billing.junction.BillingEvent;
import org.killbill.billing.subscription.api.SubscriptionBaseTransitionType;
import org.killbill.billing.usage.api.RawUsageRecord;
import org.killbill.billing.usage.api.svcs.DefaultRawUsage;
import org.killbill.billing.util.config.definition.InvoiceConfig.UsageDetailMode;
import org.slf4j.LoggerFactory;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertTrue;

public class TestSubscriptionConsumableInArrear extends TestUsageInArrearBase {

    @Test(groups = "fast")
    public void testComputeInArrearUsageInterval() throws Exception {

        final List<BillingEvent> billingEvents = new ArrayList<>();

        final String usageName1 = "erw";
        final DefaultTieredBlock block1 = createDefaultTieredBlock("unit", 100, 10, BigDecimal.ONE);
        final DefaultTier tier1 = createDefaultTierWithBlocks(block1);
        final Usage usage1 = createConsumableInArrearUsage(usageName1, BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, tier1);

        final String usageName2 = "hghg";
        final DefaultTieredBlock block2 = createDefaultTieredBlock("unit", 100, 10, BigDecimal.ONE);
        final DefaultTier tier2 = createDefaultTierWithBlocks(block2);
        final Usage usage2 = createConsumableInArrearUsage(usageName2, BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, tier2);

        final DateTime dt1 = new DateTime(2013, 3, 23, 4, 34, 59, DateTimeZone.UTC);
        final BillingEvent evt1 = createMockBillingEvent(dt1, BillingPeriod.MONTHLY, List.of(usage1, usage2), catalogEffectiveDate);
        billingEvents.add(evt1);

        final DateTime dt2 = new DateTime(2013, 4, 23, 4, 34, 59, DateTimeZone.UTC);
        final BillingEvent evt2 = createMockBillingEvent(dt2, BillingPeriod.MONTHLY, List.of(usage1), catalogEffectiveDate);
        billingEvents.add(evt2);

        final DateTime dt3 = new DateTime(2013, 5, 23, 4, 34, 59, DateTimeZone.UTC);
        final BillingEvent evt3 = createMockBillingEvent(dt3, BillingPeriod.MONTHLY, List.of(usage1, usage2), catalogEffectiveDate);
        billingEvents.add(evt3);

        final LocalDate targetDate = new LocalDate(2013, 6, 23);

        final SubscriptionUsageInArrear foo = new SubscriptionUsageInArrear(subscriptionId, accountId, invoiceId, billingEvents, targetDate, dt1, usageDetailMode, invoiceConfig, internalCallContext);
        final List<ContiguousIntervalUsageInArrear> result = foo.computeInArrearUsageInterval();
        assertEquals(result.size(), 3);

        final ContiguousIntervalUsageInArrear firstResult = result.stream()
                .filter(input -> input.getUsage().getName().equals(usageName2) && input.transitionTimes.size() == 3)
                .findFirst().get();

        assertEquals(firstResult.getUsage().getName(), usageName2);
        assertEquals(firstResult.getTransitionTimes().size(), 3);
        assertTrue(firstResult.getTransitionTimes().get(0).compareTo(dt1) == 0);
        assertTrue(internalCallContext.toLocalDate(firstResult.getTransitionTimes().get(1)).compareTo(new LocalDate(2013, 4, 15)) == 0);
        assertTrue(firstResult.getTransitionTimes().get(2).compareTo(dt2) == 0);

        final ContiguousIntervalUsageInArrear secondResult = result.stream()
                .filter(input -> input.getUsage().getName().equals(usageName1))
                .findFirst().get();

        assertEquals(secondResult.getUsage().getName(), usageName1);
        assertEquals(secondResult.getTransitionTimes().size(), 4);
        assertTrue(secondResult.getTransitionTimes().get(0).compareTo(dt1) == 0);
        assertTrue(internalCallContext.toLocalDate(secondResult.getTransitionTimes().get(1)).compareTo(new LocalDate(2013, 4, 15)) == 0);
        assertTrue(internalCallContext.toLocalDate(secondResult.getTransitionTimes().get(2)).compareTo(new LocalDate(2013, 5, 15)) == 0);
        assertTrue(internalCallContext.toLocalDate(secondResult.getTransitionTimes().get(3)).compareTo(new LocalDate(2013, 6, 15)) == 0);

        final ContiguousIntervalUsageInArrear thirdResult = result.stream()
                .filter(input -> input.getUsage().getName().equals(usageName2) && input.transitionTimes.size() == 2)
                .findFirst().get();

        assertEquals(thirdResult.getUsage().getName(), usageName2);
        assertEquals(thirdResult.getTransitionTimes().size(), 2);
        assertTrue(thirdResult.getTransitionTimes().get(0).compareTo(dt3) == 0);
        assertTrue(internalCallContext.toLocalDate(thirdResult.getTransitionTimes().get(1)).compareTo(new LocalDate(2013, 6, 15)) == 0);
    }

    @Test(groups = "fast", description = "Plan changed away and back several times on the same day, with an invoice run after each change")
    public void testPlanChangedBackAndForthOnTheSameDay() throws Exception {
        planChangedBackAndForthOnTheSameDay(UsageDetailMode.AGGREGATE);
    }

    @Test(groups = "fast", description = "Plan changed away and back several times on the same day, with an invoice run after each change")
    public void testPlanChangedBackAndForthOnTheSameDayWithDetailMode() throws Exception {
        planChangedBackAndForthOnTheSameDay(UsageDetailMode.DETAIL);
    }

    private void planChangedBackAndForthOnTheSameDay(final UsageDetailMode detailMode) throws Exception {
        final Usage usageA = createConsumableInArrearUsage("usage-a", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.ONE)));
        final Usage usageB = createConsumableInArrearUsage("usage-b", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.TEN)));

        // 14 one-hour periods alternating between A and B (so 6 returns to each), followed by a cancellation, all on the same day
        final LocalDate day = new LocalDate(2019, 5, 10);
        final int[] usagePerPeriod = {50, 120, 150, 40, 30, 75, 220, 300, 10, 5, 90, 60, 160, 99};

        final List<BillingEvent> billingEvents = new ArrayList<>();
        final List<RawUsageRecord> rawUsages = new ArrayList<>();
        final List<InvoiceItem> existingItems = new ArrayList<>();
        int usedOnA = 0;
        int usedOnB = 0;
        for (int i = 0; i <= usagePerPeriod.length; i++) {
            final DateTime effectiveDate = day.toDateTime(new LocalTime(1 + i, 0), DateTimeZone.UTC);
            final boolean isCancel = i == usagePerPeriod.length;
            final SubscriptionBaseTransitionType type = i == 0 ? SubscriptionBaseTransitionType.CREATE : (isCancel ? SubscriptionBaseTransitionType.CANCEL : SubscriptionBaseTransitionType.CHANGE);
            final List<Usage> usages = isCancel ? Collections.emptyList() : List.of(i % 2 == 0 ? usageA : usageB);
            billingEvents.add(createMockBillingEvent(BCD, effectiveDate, BillingPeriod.MONTHLY, usages, catalogEffectiveDate, type));
            if (i == 0) {
                continue;
            }

            // Usage for the period which just ended, recorded one second before its end
            rawUsages.add(new DefaultRawUsage(subscriptionId, effectiveDate.minusSeconds(1), "unit", BigDecimal.valueOf(usagePerPeriod[i - 1]), "tracking-" + i));
            if ((i - 1) % 2 == 0) {
                usedOnA += usagePerPeriod[i - 1];
            } else {
                usedOnB += usagePerPeriod[i - 1];
            }

            // Invoice run triggered by the change of plan (or the cancellation)
            final List<InvoiceItem> newItems = computeMissingUsageInvoiceItems(billingEvents, rawUsages, existingItems, day, detailMode);
            existingItems.addAll(newItems);

            // All the usage of the day is billed, by blocks of 100 units
            assertEquals(billedAmount(existingItems, "usage-a").compareTo(blocksOf100(usedOnA).multiply(BigDecimal.ONE)), 0);
            assertEquals(billedAmount(existingItems, "usage-b").compareTo(blocksOf100(usedOnB).multiply(BigDecimal.TEN)), 0);
            for (final InvoiceItem item : newItems) {
                assertEquals(item.getStartDate(), day);
                assertEquals(item.getEndDate(), day);
            }
        }
        // 710 units on A and 699 units on B
        assertEquals(billedAmount(existingItems, "usage-a").compareTo(new BigDecimal("8")), 0);
        assertEquals(billedAmount(existingItems, "usage-b").compareTo(new BigDecimal("70")), 0);

        // Nothing left to bill on later invoice runs
        assertTrue(computeMissingUsageInvoiceItems(billingEvents, rawUsages, existingItems, day, detailMode).isEmpty());
        assertTrue(computeMissingUsageInvoiceItems(billingEvents, rawUsages, existingItems, day.plusDays(1), detailMode).isEmpty());
    }

    @Test(groups = "fast", description = "Plan changed away and back on the same day, invoiced in one run")
    public void testPlanChangedBackAndForthOnTheSameDayInvoicedAtOnce() throws Exception {
        final Usage usageA = createConsumableInArrearUsage("usage-a", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.ONE)));
        final Usage usageB = createConsumableInArrearUsage("usage-b", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.TEN)));

        final LocalDate day = new LocalDate(2019, 5, 10);
        final List<BillingEvent> billingEvents = new ArrayList<>();
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(1, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageA), catalogEffectiveDate, SubscriptionBaseTransitionType.CREATE));
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(2, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageB), catalogEffectiveDate, SubscriptionBaseTransitionType.CHANGE));
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(3, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageA), catalogEffectiveDate, SubscriptionBaseTransitionType.CHANGE));
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(4, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, Collections.emptyList(), catalogEffectiveDate, SubscriptionBaseTransitionType.CANCEL));

        final List<RawUsageRecord> rawUsages = new ArrayList<>();
        rawUsages.add(new DefaultRawUsage(subscriptionId, day.toDateTime(new LocalTime(1, 59, 59), DateTimeZone.UTC), "unit", BigDecimal.valueOf(50), "tracking-1"));
        rawUsages.add(new DefaultRawUsage(subscriptionId, day.toDateTime(new LocalTime(2, 59, 59), DateTimeZone.UTC), "unit", BigDecimal.valueOf(120), "tracking-2"));
        rawUsages.add(new DefaultRawUsage(subscriptionId, day.toDateTime(new LocalTime(3, 59, 59), DateTimeZone.UTC), "unit", BigDecimal.valueOf(150), "tracking-3"));

        final List<InvoiceItem> existingItems = new ArrayList<>(computeMissingUsageInvoiceItems(billingEvents, rawUsages, Collections.emptyList(), day, UsageDetailMode.AGGREGATE));
        // 50 + 150 = 200 units on A, billed once
        assertEquals(billedAmount(existingItems, "usage-a").compareTo(new BigDecimal("2")), 0);
        assertEquals(billedAmount(existingItems, "usage-b").compareTo(new BigDecimal("20")), 0);

        assertTrue(computeMissingUsageInvoiceItems(billingEvents, rawUsages, existingItems, day, UsageDetailMode.AGGREGATE).isEmpty());
    }

    @Test(groups = "fast", description = "Periods of the same usage section on different days are billed separately")
    public void testPlanChangedBackOnTheNextDay() throws Exception {
        final Usage usageA = createConsumableInArrearUsage("usage-a", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.ONE)));
        final Usage usageB = createConsumableInArrearUsage("usage-b", BillingPeriod.MONTHLY, TierBlockPolicy.ALL_TIERS, createDefaultTierWithBlocks(createDefaultTieredBlock("unit", 100, -1, BigDecimal.TEN)));

        final LocalDate day = new LocalDate(2019, 5, 10);
        final List<BillingEvent> billingEvents = new ArrayList<>();
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(10, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageA), catalogEffectiveDate, SubscriptionBaseTransitionType.CREATE));
        billingEvents.add(createMockBillingEvent(BCD, day.toDateTime(new LocalTime(11, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageB), catalogEffectiveDate, SubscriptionBaseTransitionType.CHANGE));
        billingEvents.add(createMockBillingEvent(BCD, day.plusDays(1).toDateTime(new LocalTime(10, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, List.of(usageA), catalogEffectiveDate, SubscriptionBaseTransitionType.CHANGE));
        billingEvents.add(createMockBillingEvent(BCD, day.plusDays(1).toDateTime(new LocalTime(11, 0), DateTimeZone.UTC), BillingPeriod.MONTHLY, Collections.emptyList(), catalogEffectiveDate, SubscriptionBaseTransitionType.CANCEL));

        final List<RawUsageRecord> rawUsages = new ArrayList<>();
        rawUsages.add(new DefaultRawUsage(subscriptionId, day.toDateTime(new LocalTime(10, 59, 59), DateTimeZone.UTC), "unit", BigDecimal.valueOf(50), "tracking-1"));
        rawUsages.add(new DefaultRawUsage(subscriptionId, day.plusDays(1).toDateTime(new LocalTime(10, 59, 59), DateTimeZone.UTC), "unit", BigDecimal.valueOf(50), "tracking-2"));

        final List<InvoiceItem> items = computeMissingUsageInvoiceItems(billingEvents, rawUsages, Collections.emptyList(), day.plusDays(1), UsageDetailMode.AGGREGATE);
        final List<InvoiceItem> itemsForA = items.stream().filter(item -> "usage-a".equals(item.getUsageName())).collect(Collectors.toList());
        // One block on each day: the two periods are not merged
        assertEquals(itemsForA.size(), 2);
        assertEquals(itemsForA.get(0).getStartDate(), day);
        assertEquals(itemsForA.get(0).getAmount().compareTo(BigDecimal.ONE), 0);
        assertEquals(itemsForA.get(1).getStartDate(), day.plusDays(1));
        assertEquals(itemsForA.get(1).getAmount().compareTo(BigDecimal.ONE), 0);
    }

    private List<InvoiceItem> computeMissingUsageInvoiceItems(final List<BillingEvent> billingEvents, final List<RawUsageRecord> rawUsages, final List<InvoiceItem> existingItems,
                                                              final LocalDate targetDate, final UsageDetailMode detailMode) throws Exception {
        final SubscriptionUsageInArrear subscriptionUsageInArrear = new SubscriptionUsageInArrear(subscriptionId, accountId, invoiceId, new ArrayList<>(billingEvents), targetDate,
                                                                                                  billingEvents.get(0).getEffectiveDate(), detailMode, invoiceConfig, internalCallContext);
        return subscriptionUsageInArrear.computeMissingUsageInvoiceItems(new ArrayList<>(existingItems), new ArrayList<>(rawUsages), EMPTY_EXISTING_TRACKING_IDS,
                                                                         new InvoiceItemGeneratorLogger(invoiceId, accountId, "usage", LoggerFactory.getLogger(TestSubscriptionConsumableInArrear.class)),
                                                                         false).getInvoiceItems();
    }

    private static BigDecimal billedAmount(final List<InvoiceItem> items, final String usageName) {
        return items.stream()
                    .filter(item -> usageName.equals(item.getUsageName()))
                    .map(InvoiceItem::getAmount)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal blocksOf100(final int units) {
        return BigDecimal.valueOf(units).divide(BigDecimal.valueOf(100), 0, RoundingMode.CEILING);
    }
}
