/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
*/
package org.apache.ofbiz.product.facility.cyclecount

import org.apache.ofbiz.entity.Delegator
import org.apache.ofbiz.entity.util.EntityQuery

/**
 * The Inventory Count and Count Item statuses that the Cycle Count services and screens group together, kept in one place so
 * that a rule such as "no further work is expected on this item" is the same everywhere it is applied.
 *
 * The lists are immutable. The status ids are those of the INV_COUNT_STTS and INV_CNTI_STTS status types (see
 * CycleCountStatusSeedData.xml).
 */
final class InventoryCountStatuses {

    /** Inventory Count statuses in which counting is open: items are being counted, uploaded and decided. */
    static final List<String> COUNT_OPEN = ['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].asImmutable()
    /** Inventory Count statuses from which the count can still be cancelled. */
    static final List<String> COUNT_CANCELLABLE = ['INV_COUNT_CREATED', 'INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].asImmutable()
    /** Inventory Count statuses of a finished count, which accepts no further change to its items. */
    static final List<String> COUNT_CLOSED = ['INV_COUNT_COMPLETED', 'INV_COUNT_CANCELLED'].asImmutable()

    /** Count Item statuses in which the item can be counted and its quantity submitted. */
    static final List<String> ITEM_COUNTABLE = ['INV_CNTI_CREATED', 'INV_CNTI_ASSIGNED', 'INV_CNTI_IN_PROGRESS'].asImmutable()
    /** Count Item statuses in which the item has not yet reached review: while one remains, the count cannot advance. */
    static final List<String> ITEM_PRE_REVIEW = ['INV_CNTI_CREATED', 'INV_CNTI_ASSIGNED', 'INV_CNTI_IN_PROGRESS'].asImmutable()
    /** Count Item statuses the Supervisor can send on to a recount. */
    static final List<String> ITEM_RECOUNTABLE = ['INV_CNTI_SUBMITTED', 'INV_CNTI_REJECTED'].asImmutable()
    /** Count Item statuses after which no further work is expected on the item. */
    static final List<String> ITEM_TERMINAL = ['INV_CNTI_COMPLETED', 'INV_CNTI_REJECTED', 'INV_CNTI_RECOUNT',
                                               'INV_CNTI_CANCELLED'].asImmutable()

    /**
     * The description of a status, for a message to the user, or the status id when it has none.
     */
    static String describe(Delegator delegator, String statusId) {
        return EntityQuery.use(delegator).from('StatusItem').where('statusId', statusId).cache().queryOne()?.description ?: statusId
    }

    private InventoryCountStatuses() { }

}
