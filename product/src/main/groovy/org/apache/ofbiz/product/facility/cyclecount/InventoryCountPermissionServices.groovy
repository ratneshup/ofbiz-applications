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

/**
 * Permission logic for the Inventory Cycle Count services.
 *
 * Cycle Count is operated by Managers (Supervisors), who hold CYCLECOUNT_ADMIN. There is no separate Worker level yet:
 * counts made away from the system are uploaded by a Manager.
 */

/**
 * Permission check for services that only a Cycle Count Manager may run.
 * @return Map with hasPermission boolean and potential failure message.
 */
Map inventoryCountManagerPermission() {
    if (security.hasEntityPermission('CYCLECOUNT', '_ADMIN', parameters.userLogin)) {
        return success([hasPermission: true])
    }
    String message = label('ProductUiLabels', 'ProductCycleCountManagerPermissionError')
    return failure(message, [hasPermission: false, failMessage: message])
}
