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
import org.apache.ofbiz.entity.GenericValue
import org.apache.ofbiz.entity.condition.EntityCondition
import org.apache.ofbiz.entity.condition.EntityOperator
import org.apache.ofbiz.entity.util.EntityQuery

/**
 * Makes the services that check a Cycle Count and then change it run one at a time for each count.
 *
 * Those services read the count or its items, decide, and write. Two requests for the same count can read the same state at
 * once and both go ahead: the last two items submitted together leave the count waiting for each other, an item added while
 * the count is approved is never counted, and a count completed while a recount adds an item ends with open work. Taking the
 * count's header row first makes the second request wait until the first has committed, and then read what it committed.
 */
final class InventoryCountGuard {

    /**
     * Take the write lock of a Cycle Count's header row for the rest of the transaction. Call it before reading anything the
     * decision depends on. A count that does not exist is left to the caller to report.
     *
     * The write sets a field that never changes after creation to its own value: the row is locked and nothing is altered.
     * A status would not do, because it can be committed by another request between the read and the write, and writing it
     * back would undo that change.
     */
    static void serialize(Delegator delegator, String inventoryCountId) {
        GenericValue inventoryCount = EntityQuery.use(delegator).from('InventoryCount')
                .where('inventoryCountId', inventoryCountId).select('inventoryCountId', 'createdByUserLogin').queryOne()
        if (inventoryCount) {
            delegator.storeByCondition('InventoryCount', [createdByUserLogin: inventoryCount.createdByUserLogin],
                    EntityCondition.makeCondition('inventoryCountId', EntityOperator.EQUALS, inventoryCountId))
        }
    }

    /**
     * Take the write lock of an inventory item's row for the rest of the transaction, so that two Supervisors adding the same
     * inventory item to two different counts at once cannot both pass the "not in an open count" check: the second waits and
     * then sees the Count Item the first committed. The write sets the item's facility to its own value and alters nothing.
     * Counts are locked before inventory items, and no service locks an inventory item and then a count of another request
     * that holds it, so the order cannot deadlock.
     */
    static void serializeInventoryItem(Delegator delegator, String inventoryItemId) {
        GenericValue inventoryItem = EntityQuery.use(delegator).from('InventoryItem')
                .where('inventoryItemId', inventoryItemId).select('inventoryItemId', 'facilityId').queryOne()
        if (inventoryItem) {
            delegator.storeByCondition('InventoryItem', [facilityId: inventoryItem.facilityId],
                    EntityCondition.makeCondition('inventoryItemId', EntityOperator.EQUALS, inventoryItemId))
        }
    }

    private InventoryCountGuard() { }

}
