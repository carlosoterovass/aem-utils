/*
 * Removes CUGs (Closed User Groups) from a page tree in AEM, storing a backup first.
 *
 *   DRY_RUN = true  -> Only lists the pages that have a CUG and their principals. Nothing is modified.
 *   DRY_RUN = false -> Stores a JSON backup under BACKUP_ROOT, then removes the CUGs
 *                      (saving in batches of BATCH_SIZE). Use restore-cugs.groovy to roll back.
 *
 * Oak CUGs are stored in a protected rep:cugPolicy node (usually under jcr:content)
 * and must be removed through the AccessControlManager, not with node.remove().
 * Page versions do NOT include rep:cugPolicy, so the backup is the only way back.
 *
 * After running it on Author, the pages must be republished for the change to reach Publish.
 */

import groovy.json.JsonOutput
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.jcr.Node
import javax.jcr.security.AccessControlManager
import org.apache.jackrabbit.api.security.authorization.PrincipalSetPolicy
import org.apache.jackrabbit.commons.JcrUtils

// ===================== CONFIGURATION =====================
final String  ROOT_PATH                = "/content/portal/denv/en_US/library"
final boolean DRY_RUN                  = true
// true -> also removes "Authentication Requirement" (granite:AuthenticationRequired mixin + granite:loginPath)
final boolean INCLUDE_AUTH_REQUIREMENT = false
final String  BACKUP_ROOT              = "/var/cug-backups"
final int     BATCH_SIZE               = 200
// =========================================================

final String CUG_NODE   = "rep:cugPolicy"
final String CUG_MIXIN  = "rep:CugMixin"
final String AUTH_MIXIN = "granite:AuthenticationRequired"
final String LOGIN_PATH = "granite:loginPath"
final String TAG        = DRY_RUN ? "[DRY-RUN]" : "[REMOVED]"

AccessControlManager acm = session.accessControlManager

List<Map> entries = []
List<String> errors = []
int pagesVisited = 0

def hasMixin = { Node n, String mixin ->
    n.mixinNodeTypes*.name.contains(mixin)
}

// ===================== PHASE 1: COLLECT =====================
def collectTarget = { Node target ->
    String path = target.path

    if (target.hasNode(CUG_NODE)) {
        def policies = acm.getPolicies(path).findAll { it instanceof PrincipalSetPolicy }
        if (policies) {
            policies.each { PrincipalSetPolicy policy ->
                entries << [type: "cug", path: path, principals: policy.principals*.name.sort()]
            }
        } else {
            println "[WARN] ${path} has ${CUG_NODE} but the AccessControlManager returns no CUG policy " +
                    "(path outside cugSupportedPaths or CUG disabled?)"
        }
    }

    boolean hasAuthMixin = hasMixin(target, AUTH_MIXIN)
    boolean hasLoginPath = target.hasProperty(LOGIN_PATH)
    if (hasAuthMixin || hasLoginPath) {
        entries << [
                type     : "auth",
                path     : path,
                mixin    : hasAuthMixin,
                loginPath: hasLoginPath ? target.getProperty(LOGIN_PATH).string : null
        ]
    }
}

def walk
walk = { Node pageNode ->
    pagesVisited++
    try {
        collectTarget(pageNode)
        if (pageNode.hasNode("jcr:content")) {
            collectTarget(pageNode.getNode("jcr:content"))
        }
    } catch (Exception e) {
        String msg = "${pageNode.path}: ${e.class.simpleName} - ${e.message}"
        errors << msg
        println "[ERROR] ${msg}"
    }

    pageNode.nodes.each { Node child ->
        if (child.isNodeType("cq:Page")) walk(child)
    }
}

if (!session.nodeExists(ROOT_PATH)) {
    println "[ERROR] Path does not exist: ${ROOT_PATH}"
    return
}

println "Root: ${ROOT_PATH} | DRY_RUN: ${DRY_RUN} | INCLUDE_AUTH_REQUIREMENT: ${INCLUDE_AUTH_REQUIREMENT}"
println "-" * 80

walk(session.getNode(ROOT_PATH))

List<Map> toProcess = entries.findAll { it.type == "cug" || INCLUDE_AUTH_REQUIREMENT }

entries.findAll { it.type == "auth" && !INCLUDE_AUTH_REQUIREMENT }.each { Map e ->
    println "[INFO] Authentication Requirement at ${e.path} (loginPath: ${e.loginPath ?: '-'}) -> left untouched"
}

// ===================== PHASE 2: BACKUP =====================
String backupPath = null
if (!DRY_RUN && toProcess) {
    String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    backupPath = "${BACKUP_ROOT}/cug-backup-${stamp}"

    Node backup = JcrUtils.getOrCreateByPath(backupPath, "nt:unstructured", session)
    backup.setProperty("rootPath", ROOT_PATH)
    backup.setProperty("createdBy", session.userID)
    backup.setProperty("createdAt", Calendar.instance)
    backup.setProperty("includesAuthRequirement", INCLUDE_AUTH_REQUIREMENT)
    backup.setProperty("entries", JsonOutput.prettyPrint(JsonOutput.toJson(toProcess)))
    session.save()

    println "[BACKUP] Stored ${toProcess.size()} entries at ${backupPath}"
}

// ===================== PHASE 3: REMOVE =====================
int cugsRemoved = 0
int authRemoved = 0
int pending     = 0

toProcess.each { Map e ->
    try {
        Node target = session.getNode(e.path as String)

        if (e.type == "cug") {
            println "${TAG} CUG at ${e.path} -> principals: [${e.principals.join(', ')}]"
            if (!DRY_RUN) {
                acm.getPolicies(e.path as String)
                        .findAll { it instanceof PrincipalSetPolicy }
                        .each { acm.removePolicy(e.path as String, it) }

                // Clean up the rep:CugMixin mixin if no policy is left
                if (hasMixin(target, CUG_MIXIN) && !target.hasNode(CUG_NODE)) {
                    try {
                        target.removeMixin(CUG_MIXIN)
                    } catch (Exception ex) {
                        println "[INFO] Could not remove ${CUG_MIXIN} from ${e.path}: ${ex.message}"
                    }
                }
                cugsRemoved++
                pending++
            }
        } else {
            println "${TAG} Authentication Requirement at ${e.path} (loginPath: ${e.loginPath ?: '-'})"
            if (!DRY_RUN) {
                if (target.hasProperty(LOGIN_PATH)) target.getProperty(LOGIN_PATH).remove()
                if (hasMixin(target, AUTH_MIXIN)) target.removeMixin(AUTH_MIXIN)
                authRemoved++
                pending++
            }
        }
    } catch (Exception ex) {
        String msg = "${e.path}: ${ex.class.simpleName} - ${ex.message}"
        errors << msg
        println "[ERROR] ${msg}"
    }

    if (!DRY_RUN && pending >= BATCH_SIZE) {
        session.save()
        println "[SAVE] Saved ${pending} changes"
        pending = 0
    }
}

if (DRY_RUN) {
    session.refresh(false)
} else if (pending > 0) {
    session.save()
    println "[SAVE] Saved ${pending} changes"
}

println "-" * 80
println "Pages visited:                       ${pagesVisited}"
println "CUGs found:                          ${entries.count { it.type == 'cug' }}"
println "CUGs removed:                        ${cugsRemoved}"
println "Authentication Requirements found:   ${entries.count { it.type == 'auth' }}"
println "Authentication Requirements removed: ${authRemoved}"
println "Errors:                              ${errors.size()}"
if (backupPath) println "Backup:                              ${backupPath}"
if (DRY_RUN) println "DRY-RUN mode: nothing was modified."
