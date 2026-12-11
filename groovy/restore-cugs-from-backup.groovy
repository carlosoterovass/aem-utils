/*
 * Restores CUGs (Closed User Groups) in AEM from a backup created by remove-cugs.groovy.
 *
 *   DRY_RUN = true  -> Only lists what would be restored. Nothing is modified.
 *   DRY_RUN = false -> Recreates the CUG policies (and optionally the Authentication Requirement)
 *                      and saves the changes in batches of BATCH_SIZE.
 *
 * If a node already has a CUG, the backed-up principals are added to it (merge, nothing is removed).
 * Principals that no longer exist are skipped and reported.
 *
 * After running it on Author, the pages must be republished for the CUGs to reach Publish.
 */

import groovy.json.JsonSlurper
import java.security.Principal
import javax.jcr.Node
import javax.jcr.security.AccessControlManager
import javax.jcr.security.AccessControlPolicy
import javax.jcr.security.AccessControlPolicyIterator
import org.apache.jackrabbit.api.JackrabbitSession
import org.apache.jackrabbit.api.security.authorization.PrincipalSetPolicy
import org.apache.jackrabbit.api.security.principal.PrincipalManager

// ===================== CONFIGURATION =====================
final String  BACKUP_PATH              = "/var/cug-backups/cug-backup-20261211-090154"
final boolean DRY_RUN                  = true
// true -> also restores "Authentication Requirement" entries, if the backup contains them
final boolean RESTORE_AUTH_REQUIREMENT = true
final int     BATCH_SIZE               = 200
// =========================================================

final String AUTH_MIXIN = "granite:AuthenticationRequired"
final String LOGIN_PATH = "granite:loginPath"
final String TAG        = DRY_RUN ? "[DRY-RUN]" : "[RESTORED]"

AccessControlManager acm = session.accessControlManager
PrincipalManager principalManager = ((JackrabbitSession) session).principalManager

int cugsRestored = 0
int authRestored = 0
int skipped      = 0
int pending      = 0
List<String> errors = []

def hasMixin = { Node n, String mixin ->
    n.mixinNodeTypes*.name.contains(mixin)
}

// Returns the existing CUG policy of the node, or a new applicable one, or null if CUG is not supported there
def findCugPolicy = { String path ->
    def existing = acm.getPolicies(path).find { it instanceof PrincipalSetPolicy }
    if (existing) return existing as PrincipalSetPolicy

    AccessControlPolicyIterator applicable = acm.getApplicablePolicies(path)
    while (applicable.hasNext()) {
        AccessControlPolicy policy = applicable.nextAccessControlPolicy()
        if (policy instanceof PrincipalSetPolicy) return policy as PrincipalSetPolicy
    }
    return null
}

// ===================== LOAD BACKUP =====================
if (!session.nodeExists(BACKUP_PATH)) {
    println "[ERROR] Backup does not exist: ${BACKUP_PATH}"
    return
}

Node backup = session.getNode(BACKUP_PATH)
List<Map> entries = new JsonSlurper().parseText(backup.getProperty("entries").string) as List<Map>

println "Backup: ${BACKUP_PATH}"
println "Original root: ${backup.getProperty('rootPath').string} | " +
        "created by ${backup.getProperty('createdBy').string} at ${backup.getProperty('createdAt').date.time}"
println "DRY_RUN: ${DRY_RUN} | RESTORE_AUTH_REQUIREMENT: ${RESTORE_AUTH_REQUIREMENT} | entries: ${entries.size()}"
println "-" * 80

// ===================== RESTORE =====================
entries.each { Map e ->
    String path = e.path as String
    try {
        if (!session.nodeExists(path)) {
            println "[WARN] ${path} no longer exists -> skipped"
            skipped++
            return
        }

        if (e.type == "cug") {
            List<Principal> principals = []
            List<String> missing = []
            (e.principals as List<String>).each { String name ->
                Principal principal = principalManager.getPrincipal(name)
                if (principal) {
                    principals << principal
                } else {
                    missing << name
                }
            }

            if (missing) {
                println "[WARN] ${path}: principals not found, skipped: [${missing.join(', ')}]"
            }
            if (!principals) {
                println "[WARN] ${path}: no valid principals left -> CUG not restored"
                skipped++
                return
            }

            PrincipalSetPolicy policy = findCugPolicy(path)
            if (!policy) {
                println "[WARN] ${path}: no CUG policy applicable (path outside cugSupportedPaths or CUG disabled?) -> skipped"
                skipped++
                return
            }

            println "${TAG} CUG at ${path} -> principals: [${principals*.name.join(', ')}]"
            if (!DRY_RUN) {
                policy.addPrincipals(principals as Principal[])
                acm.setPolicy(path, policy)
                cugsRestored++
                pending++
            }

        } else if (e.type == "auth") {
            if (!RESTORE_AUTH_REQUIREMENT) {
                println "[INFO] Authentication Requirement at ${path} -> not restored (RESTORE_AUTH_REQUIREMENT = false)"
                return
            }

            println "${TAG} Authentication Requirement at ${path} (loginPath: ${e.loginPath ?: '-'})"
            if (!DRY_RUN) {
                Node target = session.getNode(path)
                if (e.mixin && !hasMixin(target, AUTH_MIXIN)) target.addMixin(AUTH_MIXIN)
                if (e.loginPath) target.setProperty(LOGIN_PATH, e.loginPath as String)
                authRestored++
                pending++
            }
        }
    } catch (Exception ex) {
        String msg = "${path}: ${ex.class.simpleName} - ${ex.message}"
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
println "CUGs restored:                        ${cugsRestored}"
println "Authentication Requirements restored: ${authRestored}"
println "Skipped:                              ${skipped}"
println "Errors:                               ${errors.size()}"
if (DRY_RUN) println "DRY-RUN mode: nothing was modified."
