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
import org.apache.ofbiz.entity.Delegator
import org.apache.ofbiz.entity.GenericEntityException
import org.apache.ofbiz.entity.GenericValue

/**
 * Writes the audit log of the Cycle Count (InventoryCountStatus).
 *
 * The log is append-only and written only by the Cycle Count services themselves, in the transaction of the change they
 * record, so there is no service that creates a row on its own: nobody can add a row that no change of status belongs to.
 */
final class InventoryCountAudit {

    /**
     * Append one row to the audit log of a Cycle Count, or of one of its items when an item sequence is given.
     * @param statusId the status the Count or Count Item has entered, or keeps when only a note is recorded
     * @param changeReason optional note; the corrected quantity and its reason are recorded here
     * @throws GenericEntityException when the row cannot be stored, which rolls back the change it belongs to
     */
    static void record(Delegator delegator, GenericValue userLogin, String inventoryCountId, String itemSeqId, String statusId,
                       String changeReason = null) throws GenericEntityException {
        GenericValue row = delegator.makeValue('InventoryCountStatus', [inventoryCountId: inventoryCountId,
                statusId: statusId, statusDate: UtilDateTime.nowTimestamp(), changeByUserLoginId: userLogin?.userLoginId])
        row.countStatusId = delegator.getNextSeqId('InventoryCountStatus')
        if (itemSeqId) {
            row.itemSeqId = itemSeqId
        }
        if (changeReason) {
            row.changeReason = changeReason
        }
        row.create()
    }

    private InventoryCountAudit() { }

}
