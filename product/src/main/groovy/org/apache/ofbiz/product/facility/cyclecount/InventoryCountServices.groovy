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

import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue

/**
 * Add one inventory item to a draft Cycle Count as a Count Item. The item starts as Created, with no worker assigned; the user
 * who submits its count is the one it is credited to.
 *
 * The inventory item must belong to the count's facility and be countable: not already in an open count, with a location
 * and with stock on hand. The check is made here as well as on the Add Items screen, because the inventory can change
 * between the search and the click.
 * @return Map with the new itemSeqId.
 */
Map addInventoryCountItem() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    require(inventoryCount.statusId == 'INV_COUNT_CREATED', 'ProductUiLabels', 'ProductCycleCountItemsOnlyInDraft')
    // The count is locked above and the inventory item here, so that a second count adding the same item waits for this one.
    InventoryCountGuard.serializeInventoryItem(delegator, parameters.inventoryItemId)
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', parameters.inventoryItemId).queryOne()
    require(inventoryItem && inventoryItem.facilityId == inventoryCount.facilityId
            && inventoryItem.inventoryItemTypeId == 'NON_SERIAL_INV_ITEM',
            'ProductUiLabels', 'ProductCycleCountInventoryNotInFacility', [inventoryItemId: parameters.inventoryItemId])
    String openCountId = InventoryCountCandidates.openCountsOf(delegator, [inventoryItem.inventoryItemId])[inventoryItem.inventoryItemId]
    String reasonKey = InventoryCountCandidates.unusableReasonKey(inventoryItem, openCountId)
    require(!reasonKey, 'ProductUiLabels', reasonKey, [inventoryCountId: openCountId])

    Map itemResult = run(service: 'createInventoryCountItem', with: [inventoryCountId: inventoryCount.inventoryCountId,
            productId: inventoryItem.productId, inventoryItemId: inventoryItem.inventoryItemId,
            locationSeqId: inventoryItem.locationSeqId])
    return success([itemSeqId: itemResult.itemSeqId])
}

/**
 * Create an empty Cycle Count: the header only, with its Created audit row. The Supervisor adds the inventory to count
 * in a second step, so that the choice of items can be made by searching and ticking rather than by typing criteria.
 *
 * A Cycle Count always starts as Created. The status is not an input, so a caller cannot create a count in any other status
 * and skip the validated transitions that every later change goes through.
 * @return Map with the new inventoryCountId.
 */
Map createInventoryCount() {
    require(from('Facility').where('facilityId', parameters.facilityId).queryOne() as boolean, 'ProductUiLabels',
            'ProductCycleCountFacilityNotFound', [facilityId: parameters.facilityId])
    GenericValue inventoryCount = makeValue('InventoryCount', [inventoryCountId: delegator.getNextSeqId('InventoryCount'),
            countName: parameters.countName, facilityId: parameters.facilityId, statusId: 'INV_COUNT_CREATED',
            dueDate: parameters.dueDate, createdDate: UtilDateTime.nowTimestamp(),
            createdByUserLogin: parameters.userLogin.userLoginId])
    inventoryCount.create()
    InventoryCountAudit.record(delegator, parameters.userLogin, inventoryCount.inventoryCountId, null, 'INV_COUNT_CREATED')
    return success('ProductUiLabels', 'ProductCycleCountHeaderCreated', [inventoryCountId: inventoryCount.inventoryCountId],
            [inventoryCountId: inventoryCount.inventoryCountId])
}

/**
 * Create a Count Item in an existing Cycle Count, with its Created audit row. The itemSeqId is the next sub-sequence of the
 * count. An item always starts as Created and with no worker assigned: its status, assignee, quantities and links to other
 * items are written by the workflow services, which validate every change and audit it. The inventory item must be a
 * non-serialized one of the count's facility and product, in a count that is not finished, and must not be open in another
 * count. Whether the count is still a draft is for addInventoryCountItem to decide, since a recount adds an item to a count
 * in review.
 * @return Map with the new itemSeqId.
 */
Map createInventoryCountItem() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', parameters.inventoryCountId).queryOne()
    require(inventoryCount as boolean, 'ProductUiLabels', 'ProductCycleCountNotFound')
    // The target is checked here, not only by addInventoryCountItem, so that no caller can put into a count an item that
    // belongs to another facility or product, a count that is finished, or inventory that is open in another count.
    require(!InventoryCountStatuses.COUNT_CLOSED.contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountClosed',
            [inventoryCountId: inventoryCount.inventoryCountId, statusId: inventoryCount.statusId])
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', parameters.inventoryItemId).queryOne()
    require(inventoryItem && inventoryItem.facilityId == inventoryCount.facilityId
            && inventoryItem.productId == parameters.productId && inventoryItem.inventoryItemTypeId == 'NON_SERIAL_INV_ITEM',
            'ProductUiLabels', 'ProductCycleCountInventoryNotInFacility', [inventoryItemId: parameters.inventoryItemId])
    String otherCountId = InventoryCountCandidates.openCountOutside(delegator, inventoryItem.inventoryItemId,
            inventoryCount.inventoryCountId)
    require(!otherCountId, 'ProductUiLabels', 'ProductCycleCountReasonInOpenCount', [inventoryCountId: otherCountId])
    GenericValue item = makeValue('InventoryCountItem', [inventoryCountId: inventoryCount.inventoryCountId,
            statusId: 'INV_CNTI_CREATED', locationSeqId: parameters.locationSeqId, productId: parameters.productId,
            productIdentifier: parameters.productIdentifier, inventoryItemId: parameters.inventoryItemId,
            comments: parameters.comments, createdDate: UtilDateTime.nowTimestamp(),
            createdByUserLogin: parameters.userLogin.userLoginId])
    delegator.setNextSubSeqId(item, 'itemSeqId', 5, 1)
    item.create()
    InventoryCountAudit.record(delegator, parameters.userLogin, inventoryCount.inventoryCountId, item.itemSeqId, 'INV_CNTI_CREATED')
    return success([itemSeqId: item.itemSeqId])
}
