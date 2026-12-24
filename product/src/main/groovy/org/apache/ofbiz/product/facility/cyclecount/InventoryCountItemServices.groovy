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

import org.apache.ofbiz.base.util.UtilFormatOut
import org.apache.ofbiz.base.util.UtilDateTime
import org.apache.ofbiz.entity.GenericValue

import java.sql.Timestamp

/*
 * The services of one Count Item: submitting the quantity counted, and the Supervisor's decisions on it (accept, reject and
 * correct the quantity). Each decision is applied on its own and at once, regardless of the other items of the Cycle Count,
 * and all of its writes happen in one transaction: a failure part way leaves nothing behind.
 */

/**
 * Submit the quantity counted for a Count Item.
 *
 * The counted quantity is stored together with a fresh snapshot of the quantity on hand, taken now rather than when the
 * item was created, because stock can legitimately move in between. Any variance between the two, however small, sends
 * the item to the Supervisor as submitted. An exact match needs no decision: the item is completed at once, no adjustment
 * is posted, and the last-counted date is stamped as an accepted count would.
 *
 * A count made away from the system, on a printed list or a spreadsheet, is entered this way. Nothing was held while the
 * counting happened, so stock that moved meanwhile shows up as variance.
 *
 * The count is credited to countedByUserLogin when a manager enters it for one of the facility's counters, and otherwise to
 * the user submitting it. The audit row always records the user submitting.
 * @return Map with outcomeStatusId (INV_CNTI_SUBMITTED or INV_CNTI_COMPLETED), the variance and the on-hand snapshot.
 */
Map submitInventoryCountItem() {
    // The count is locked before it or its item is read.
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    BigDecimal counted = parameters.quantity
    require(counted >= BigDecimal.ZERO, 'ProductUiLabels', 'ProductCycleCountInvalidQuantity', [itemSeqId: item.itemSeqId])
    require(item.statusId == 'INV_CNTI_CREATED', 'ProductUiLabels', 'ProductCycleCountNotSubmittable',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)])
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    require(['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])
    // Locked before the on-hand snapshot, so that stock being issued or received is either in it or waits for it.
    InventoryCountWorker.serializeInventoryItem(delegator, item.inventoryItemId)
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', item.inventoryItemId).queryOne()
    require(inventoryItem as boolean, 'ProductUiLabels', 'ProductCycleCountNothingToAccept', itemKey)

    String countedBy = parameters.countedByUserLogin ?: parameters.userLogin.userLoginId
    require(InventoryCountWorker.mayBeCreditedWithCount(delegator, inventoryCount.facilityId, countedBy, parameters.userLogin),
            'ProductUiLabels', 'ProductCycleCountCounterNotAllowed', [userLoginId: countedBy])

    BigDecimal systemQuantity = inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO
    BigDecimal variance = counted - systemQuantity
    Map fieldUpdates = [quantity: counted, systemQuantityOnHand: systemQuantity, countedByUserLogin: countedBy,
            submittedDate: UtilDateTime.nowTimestamp()]
    boolean exactMatch = variance == BigDecimal.ZERO
    String outcomeStatusId = exactMatch ? 'INV_CNTI_COMPLETED' : 'INV_CNTI_SUBMITTED'
    run(service: 'changeInventoryCountItemStatus', with: [inventoryCountId: item.inventoryCountId,
            itemSeqId: item.itemSeqId, statusId: outcomeStatusId, expectedStatusId: 'INV_CNTI_CREATED',
            changeReason: exactMatch ? label('ProductUiLabels', 'ProductCycleCountAutoCompleteReason') : parameters.changeReason]
            + fieldUpdates)
    if (exactMatch) {
        run(service: 'stampProductFacilityLocationCountDate', with: [productId: item.productId,
                facilityId: inventoryCount.facilityId, locationSeqId: item.locationSeqId, countDate: UtilDateTime.nowTimestamp()])
    }

    return success('ProductUiLabels', exactMatch ? 'ProductCycleCountAutoCompleted' : 'ProductCycleCountSubmitted',
            [itemSeqId: item.itemSeqId, inventoryCountId: item.inventoryCountId, counted: counted,
             systemQuantity: systemQuantity, variance: variance],
            [outcomeStatusId: outcomeStatusId, variance: variance, systemQuantityOnHand: systemQuantity])
}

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
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(item.statusId == 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountNotSubmitted',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)])
    GenericValue acceptor = parameters.userLogin
    // Taken after the count, as the guard requires, and before the on-hand quantity is read for the check below.
    InventoryCountWorker.serializeInventoryItem(delegator, item.inventoryItemId)
    GenericValue inventoryItem = from('InventoryItem').where('inventoryItemId', item.inventoryItemId).queryOne()
    require(inventoryItem && item.quantity != null && item.systemQuantityOnHand != null, 'ProductUiLabels',
            'ProductCycleCountNothingToAccept', itemKey)
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    // Stock transferred since it was counted must not be adjusted in the facility it moved to.
    require(inventoryItem.facilityId == inventoryCount.facilityId, 'ProductUiLabels', 'ProductCycleCountInventoryNotInFacility',
            [inventoryItemId: item.inventoryItemId])

    BigDecimal quantityOnHandVar = item.quantity - item.systemQuantityOnHand
    BigDecimal onHandNow = inventoryItem.quantityOnHandTotal ?: BigDecimal.ZERO
    // The Manager confirmed the stock the adjustment would start from. If it has changed, they have to look again.
    require(!parameters.expectedQuantityOnHand || (new BigDecimal(parameters.expectedQuantityOnHand) <=> onHandNow) == 0,
            'ProductUiLabels', 'ProductCycleCountStockChanged', [itemSeqId: item.itemSeqId,
            onHand: UtilFormatOut.formatDecimalNumber(onHandNow, '#,##0.00####', parameters.locale)])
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
 * Reject a submitted Count Item: the count is judged invalid, so the item is closed with no adjustment. Unlike an accepted
 * item it leaves no last-counted date on the location, because a count that was thrown away does not show that the stock
 * was counted.
 * @return Map with the standard success response.
 */
Map rejectInventoryCountItem() {
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
    Map itemKey = [inventoryCountId: parameters.inventoryCountId, itemSeqId: parameters.itemSeqId]
    GenericValue item = from('InventoryCountItem').where(itemKey).queryOne()
    require(item as boolean, 'ProductUiLabels', 'ProductCycleCountItemNotFound', itemKey)
    require(item.statusId == 'INV_CNTI_SUBMITTED', 'ProductUiLabels', 'ProductCycleCountNotSubmitted',
            [itemSeqId: item.itemSeqId, statusId: InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)])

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
    InventoryCountWorker.serialize(delegator, parameters.inventoryCountId)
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
            [itemSeqId: item.itemSeqId, status: InventoryCountWorker.describeStatus(delegator, item.statusId, parameters.locale)])
    GenericValue inventoryCount = from('InventoryCount').where('inventoryCountId', item.inventoryCountId).queryOne()
    require(['INV_COUNT_APPROVED', 'INV_COUNT_REVIEW'].contains(inventoryCount.statusId), 'ProductUiLabels', 'ProductCycleCountNotOpen',
            [inventoryCountId: inventoryCount.inventoryCountId,
             statusId: InventoryCountWorker.describeStatus(delegator, inventoryCount.statusId, parameters.locale)])

    BigDecimal oldQuantity = item.quantity
    run(service: 'updateInventoryCountItem', with: itemKey + [quantity: newQuantity])
    run(service: 'createInventoryCountStatus', with: itemKey + [statusId: item.statusId,
            changeReason: label('ProductUiLabels', 'ProductCycleCountQuantityChangeNote',
                    [oldQuantity: oldQuantity, newQuantity: newQuantity, reason: reason])])
    return success('ProductUiLabels', 'ProductCycleCountQuantityUpdated',
            [itemSeqId: item.itemSeqId, oldQuantity: oldQuantity, newQuantity: newQuantity], [:])
}
