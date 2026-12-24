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

import org.apache.ofbiz.service.ServiceUtil

/*
 * Events of the Cycle Count screens that answer with something other than a page.
 */

/**
 * Download the CSV of the items of a Cycle Count that are still waiting to be counted (see exportInventoryCountCsv).
 * When there is nothing to download, or the user may not export, the event ends in error and the usual message is shown.
 * @return the event response, success once the file has been written to the response
 */
Map exportInventoryCountCsv() {
    Map result = dispatcher.runSync('exportInventoryCountCsv', [inventoryCountId: parameters.inventoryCountId,
            userLogin: userLogin, locale: locale])
    if (ServiceUtil.isError(result)) {
        return error(ServiceUtil.getErrorMessage(result))
    }
    response.characterEncoding = 'UTF-8'
    response.contentType = 'text/csv; charset=UTF-8'
    response.setHeader('Content-Disposition', "attachment; filename=\"${result.fileName}\"".toString())
    response.setHeader('Cache-Control', 'no-store')
    response.writer.write(result.csvContent)
    response.writer.flush()
    return success()
}
