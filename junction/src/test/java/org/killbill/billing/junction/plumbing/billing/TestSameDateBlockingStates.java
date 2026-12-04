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

package org.killbill.billing.junction.plumbing.billing;

import java.util.List;
import java.util.UUID;

import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.killbill.billing.entitlement.api.BlockingState;
import org.killbill.billing.entitlement.api.BlockingStateType;
import org.killbill.billing.junction.DefaultBlockingState;
import org.killbill.billing.junction.JunctionTestSuiteNoDB;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;

// https://github.com/killbill/killbill/issues/2328
// Two billing blocking states for the same subscription and service, with the same effective date.
// Runs through the real path: getAggregateBlockingEventsPerSubscription (sort) -> createBlockingDurations.
// Input lists are passed in the OPPOSITE order of creation, so only the sort decides the outcome.
public class TestSameDateBlockingStates extends JunctionTestSuiteNoDB {

    private static final DateTime T = new DateTime(2024, 3, 1, 0, 0, 0, DateTimeZone.UTC);

    @Test(groups = "fast")
    public void testBlockThenUnblockSameDate() {
        final UUID subscriptionId = UUID.randomUUID();
        final BlockingState block = state(subscriptionId, true, T.minusHours(2));   // written first
        final BlockingState unblock = state(subscriptionId, false, T.minusHours(1)); // written last

        final List<DisabledDuration> durations = durations(unblock, block);

        // Last write is "unblocked": no disabled duration at all.
        assertEquals(durations.size(), 0);
    }

    @Test(groups = "fast")
    public void testUnblockThenBlockSameDate() {
        final UUID subscriptionId = UUID.randomUUID();
        final BlockingState unblock = state(subscriptionId, false, T.minusHours(2)); // written first
        final BlockingState block = state(subscriptionId, true, T.minusHours(1));    // written last

        final List<DisabledDuration> durations = durations(block, unblock);

        // Last write is "blocked": one open-ended disabled duration starting at T.
        assertEquals(durations.size(), 1);
        assertEquals(durations.get(0).getStart().compareTo(T), 0);
        assertEquals(durations.get(0).getEnd(), null);
    }

    private List<DisabledDuration> durations(final BlockingState... subscriptionStates) {
        final List<BlockingState> sorted = blockingCalculator.getAggregateBlockingEventsPerSubscription(null, List.of(subscriptionStates), List.of(), List.of());
        return blockingCalculator.createBlockingDurations(sorted);
    }

    private static BlockingState state(final UUID subscriptionId, final boolean blockBilling, final DateTime createdDate) {
        return new DefaultBlockingState(UUID.randomUUID(), subscriptionId, BlockingStateType.SUBSCRIPTION,
                                        blockBilling ? "BLOCK" : "UNBLOCK", "SVC",
                                        false, false, blockBilling,
                                        T, createdDate, createdDate, null);
    }
}
