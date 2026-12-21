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

import java.sql.Timestamp

/*
 * The Supervisor's decisions on a submitted Count Item: Accept, Reject and Recount (a rejected item can still be recounted).
 * Each one is applied on its own and at once, regardless of the other items of the Cycle Count, and all of its writes
 * happen in one transaction: a failure part way leaves nothing behind.
 */

/**
 * Accept a submitted Count Item: post the adjustment that brings the inventory item to the counted quantity, complete the
 * item, and stamp the date the product was last counted at the location.
 *
 * The adjustment is the variance the worker found: the counted quantity less the on-hand snapshot taken when the item was
 * submitted. It is added to the quantity on hand at the moment of the decision, so stock that was received or issued between
 * the count and the decision is kept and not overwritten. A variance that would take the quantity on hand below zero is
 * refused, since it means stock left that the worker still counted. Should the counted quantity equal the snapshot there is
 * nothing to reconcile, so the item is completed without creating a Physical Inventory.
 *
 * The adjustment is posted as the system user, because posting it also writes accounting entries that need permissions a
 * Cycle Count Manager does not hold. That must not be a way round the Facility permissions, so the accepting Manager has to pass
 * the Catalog or Facility create test that the adjustment services apply (the rule of facilityGenericPermission) before
 * anything is posted; a Manager who does not is refused and nothing is changed. The Manager is recorded on the adjustment as
 * its party and as changeByUserLoginId, and is the actor of the audit row.
 * @return Map with the physicalInventoryId (absent when nothing needed adjusting) and the quantityOnHandVar.
 */
Map acceptInventoryCountItem() {
    // The count is locked before the item is read, so that a correction of its quantity made at the same time cannot slip in
    // between the read and the adjustment.
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(item.statusId == 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountNotSubmitted',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountStatuses.describe(delegator, item.statusId)])
    GenericValue acceptor = parameters.userLogin
    // Taken after the count, as the guard requires, and before the on-hand quantity is read for the check below.
    InventoryCountGuard.serializeInventoryItem(delegator, item.inventoryItemId)
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', item.inventoryItemId).queryOne()
    require(inventoryItem && item.quantity != null && item.systemQuantityOnHand != null, 'ProductUiLabels',
            'ProductCycleCountNothingToAccept', itemKey)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()

    BigDecimal quantityOnHandVar = item.quantity - item.systemQuantityOnHand
    BigDecimal onHandNow = inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO
    require(onHandNow + quantityOnHandVar >= BigDecimal.ZERO, 'ProductUiLabels', 'ProductCycleCountAcceptWouldGoNegative',
            [itemSeqId: item.itemSeqId, variance: quantityOnHandVar, onHand: onHandNow])
    Map fieldUpdates = [:]
    String physicalInventoryId = null
    if (quantityOnHandVar != BigDecimal.ZERO) {
        // The party is only needed to record an adjustment, so an item with no variance can be accepted without one.
        require(acceptor.partyId as boolean, 'ProductUiLabels', 'ProductCycleCountAcceptorPartyMissing',
                [userLoginId: acceptor.userLoginId])
        require(security.hasEntityPermission('FACILITY', '_CREATE', acceptor) || security.hasEntityPermission('CATALOG', '_CREATE', acceptor),
                'ProductUiLabels', 'ProductCycleCountAcceptNoStockPermission',
                [userLoginId: acceptor.userLoginId, itemSeqId: item.itemSeqId])
        GenericValue systemLogin = from('UserLogin').where('userLoginId', 'system').queryOne()
        require(systemLogin as boolean, 'ProductUiLabels', 'ProductCycleCountSystemLoginMissing')
        Map adjustmentResult = run(service: 'createPhysicalInventoryAndVariance', with: [inventoryItemId: inventoryItem.inventoryItemId,
                physicalInventoryDate: UtilDateTime.nowTimestamp(), partyId: acceptor.partyId, varianceReasonId: 'VAR_CYCLE_COUNT',
                quantityOnHandVar: quantityOnHandVar, availableToPromiseVar: quantityOnHandVar, comments: parameters.changeReason,
                inventoryCountId: item.inventoryCountId, countItemSeqId: item.itemSeqId, changeByUserLoginId: acceptor.userLoginId,
                userLogin: systemLogin])
        physicalInventoryId = adjustmentResult.physicalInventoryId
        fieldUpdates.physicalInventoryId = physicalInventoryId
    }

    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_COMPLETED', expectedStatusId: 'INV_CNTI_SUBMITTED',
            changeReason: parameters.changeReason] + fieldUpdates)
    Timestamp decisionDate = UtilDateTime.nowTimestamp()
    run(service: 'stampProductFacilityLocationCountDate', with: [productId: item.productId,
            facilityId: inventoryCount.facilityId, locationSeqId: item.locationSeqId, countDate: decisionDate])

    return success('ProductUiLabels', 'ProductCycleCountAccepted', [itemSeqId: item.itemSeqId,
            inventoryCountId: item.inventoryCountId, quantityOnHandVar: quantityOnHandVar],
            [physicalInventoryId: physicalInventoryId, quantityOnHandVar: quantityOnHandVar])
}

/**
 * Reject a submitted Count Item: the count is judged invalid, so the item is closed with no adjustment. A rejected item is
 * not final: it can still be sent on to Recount. Unlike an accepted item it leaves no last-counted date on the location,
 * because a count that was thrown away does not show that the stock was counted.
 * @return Map with the standard success response.
 */
Map rejectInventoryCountItem() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(item.statusId == 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountNotSubmitted',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountStatuses.describe(delegator, item.statusId)])

    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_REJECTED', expectedStatusId: 'INV_CNTI_SUBMITTED',
            changeReason: parameters.changeReason])
    return success('ProductUiLabels', 'ProductCycleCountRejected', [itemSeqId: item.itemSeqId,
            inventoryCountId: item.inventoryCountId], [:])
}

/**
 * Correct the counted quantity of a Submitted Count Item, for a Supervisor who finds a mistake in it before deciding, so the
 * item need not be rejected and counted again. It works while the Cycle Count is approved or in review. The on-hand snapshot taken
 * at submit stays, so the variance simply follows the new quantity; the item stays Submitted and no inventory is adjusted.
 *
 * The old quantity, the new one, the reason and the user are written to the item's audit log as a further Submitted row, because
 * the status itself does not change. A reason is required and has to fit the audit row.
 * @return Map with the standard success response.
 */
Map updateInventoryCountItemQuantity() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    BigDecimal newQuantity = parameters.quantity
    require(newQuantity >= BigDecimal.ZERO, 'ProductUiLabels', 'ProductCycleCountInvalidQuantity', [itemSeqId: item.itemSeqId])
    String reason = parameters.changeReason?.trim()
    require(reason as boolean, 'ProductUiLabels', 'ProductCycleCountQuantityReasonRequired', itemKey)
    // The audit row holds the note, with both quantities, in a 255 character field; this leaves room for them.
    int maxReasonLength = 150
    require(reason.length() <= maxReasonLength, 'ProductUiLabels', 'ProductCycleCountQuantityReasonTooLong', [max: maxReasonLength])
    require(item.statusId == 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountQuantityNotEditable',
            [itemSeqId: item.itemSeqId, status: InventoryCountStatuses.describe(delegator, item.statusId)])
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    require(InventoryCountStatuses.COUNT_OPEN.contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountStatuses.describe(delegator, inventoryCount.statusId)])

    BigDecimal oldQuantity = item.quantity
    item.quantity = newQuantity
    item.store()
    InventoryCountAudit.record(delegator, parameters.userLogin, item.inventoryCountId, item.itemSeqId, item.statusId,
            label('ProductUiLabels', 'ProductCycleCountQuantityChangeNote',
                    [oldQuantity: oldQuantity, newQuantity: newQuantity, reason: reason]))
    return success('ProductUiLabels', 'ProductCycleCountQuantityUpdated',
            [itemSeqId: item.itemSeqId, oldQuantity: oldQuantity, newQuantity: newQuantity], [:])
}

/**
 * Recount a submitted or a rejected Count Item: the original item is closed as superseded and a new item for the same
 * inventory is created in the same Cycle Count, linked to it through parentItemSeqId and assigned to the worker who counted
 * the original. A recount can itself be recounted, with no limit. The Cycle Count never moves back out of review because of
 * the new item.
 *
 * The new item is created before the original is closed, so the check that advances the Cycle Count to review sees it.
 * @return Map with the itemSeqId of the new Count Item.
 */
Map recountInventoryCountItem() {
    InventoryCountGuard.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(InventoryCountStatuses.ITEM_RECOUNTABLE.contains(item.statusId), 'ProductUiLabels', 'ProductCycleCountNotRecountable',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountStatuses.describe(delegator, item.statusId)])
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    require(!InventoryCountStatuses.COUNT_CLOSED.contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountClosed',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountStatuses.describe(delegator, inventoryCount.statusId)])

    // A rejected item is closed, so its inventory may have been added to another count since. Recounting it would then leave
    // the inventory open in two counts, and accepting both would post the same variance twice.
    String otherCountId = item.inventoryItemId
            ? InventoryCountCandidates.openCountOutside(delegator, item.inventoryItemId, item.inventoryCountId) : null
    require(!otherCountId, 'ProductUiLabels', 'ProductCycleCountReasonInOpenCount', [inventoryCountId: otherCountId])

    Map newItemResult = run(service: 'createInventoryCountItem', with: [inventoryCountId: item.inventoryCountId,
            productId: item.productId, inventoryItemId: item.inventoryItemId, locationSeqId: item.locationSeqId,
            productIdentifier: item.productIdentifier])
    // The new item is linked to the one it supersedes and given to the same worker through the status service, so that
    // the assignment is a validated, audited step like any other.
    Map assignedFields = [parentItemSeqId: item.itemSeqId]
    if (item.countedByUserLogin) {
        assignedFields.countedByUserLogin = item.countedByUserLogin
    }
    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: newItemResult.itemSeqId, statusId: 'INV_CNTI_ASSIGNED', expectedStatusId: 'INV_CNTI_CREATED',
            changeReason: label('ProductUiLabels', 'ProductCycleCountRecountReason', [itemSeqId: item.itemSeqId])] + assignedFields)

    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: 'INV_CNTI_RECOUNT', expectedStatusId: item.statusId,
            changeReason: parameters.changeReason])
    return success('ProductUiLabels', 'ProductCycleCountRecounted', [itemSeqId: item.itemSeqId,
            inventoryCountId: item.inventoryCountId, newItemSeqId: newItemResult.itemSeqId],
            [newItemSeqId: newItemResult.itemSeqId])
}
