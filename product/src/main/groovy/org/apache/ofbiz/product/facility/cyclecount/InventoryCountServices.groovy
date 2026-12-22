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
            statusId: 'INV_CNTI_CREATED', productId: inventoryItem.productId, inventoryItemId: inventoryItem.inventoryItemId,
            locationSeqId: inventoryItem.locationSeqId])
    run(service: 'createInventoryCountStatus', with: [inventoryCountId: inventoryCount.inventoryCountId,
            itemSeqId: itemResult.itemSeqId, statusId: 'INV_CNTI_CREATED'])
    return success([itemSeqId: itemResult.itemSeqId])
}

/**
 * Create an empty Cycle Count: the header only, with its Created audit row. The Supervisor adds the inventory to count
 * in a second step, so that the choice of items can be made by searching and ticking rather than by typing criteria.
 *
 * A Cycle Count always starts as Created. The status is not an input, so a caller cannot start a count in any other status
 * and skip the validated transitions that every later change goes through.
 * @return Map with the new inventoryCountId.
 */
Map createCycleCount() {
    require(from('Facility').where('facilityId', parameters.facilityId).queryOne() as boolean, 'ProductUiLabels',
            'ProductCycleCountFacilityNotFound', [facilityId: parameters.facilityId])
    Map countResult = run(service: 'createInventoryCount', with: [countName: parameters.countName,
            facilityId: parameters.facilityId, statusId: 'INV_COUNT_CREATED', dueDate: parameters.dueDate])
    run(service: 'createInventoryCountStatus', with: [inventoryCountId: countResult.inventoryCountId,
            statusId: 'INV_COUNT_CREATED'])
    return success('ProductUiLabels', 'ProductCycleCountHeaderCreated', [inventoryCountId: countResult.inventoryCountId],
            [inventoryCountId: countResult.inventoryCountId])
}
