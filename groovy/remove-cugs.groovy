/*
 * Removes CUGs (Closed User Groups) from a page tree in AEM.
 *
 *   DRY_RUN = true  -> Only lists the pages that have a CUG and their principals. Nothing is modified.
 *   DRY_RUN = false -> Removes the CUGs and saves the changes (in batches of BATCH_SIZE).
 *
 * Oak CUGs are stored in a protected rep:cugPolicy node (usually under jcr:content)
 * and must be removed through the AccessControlManager, not with node.remove().
 *
 * After running it on Author, the pages must be republished for the change to reach Publish.
 */

import javax.jcr.Node
import javax.jcr.security.AccessControlManager
import org.apache.jackrabbit.api.security.authorization.PrincipalSetPolicy

// ===================== CONFIGURATION =====================
final String  ROOT_PATH                = "/content/portal/denv/en_US/library"
final boolean DRY_RUN                  = true
// true -> also removes "Authentication Requirement" (granite:AuthenticationRequired mixin + granite:loginPath)
final boolean INCLUDE_AUTH_REQUIREMENT = false
final int     BATCH_SIZE               = 200
// =========================================================

final String CUG_NODE   = "rep:cugPolicy"
final String CUG_MIXIN  = "rep:CugMixin"
final String AUTH_MIXIN = "granite:AuthenticationRequired"
final String LOGIN_PATH = "granite:loginPath"
final String TAG        = DRY_RUN ? "[DRY-RUN]" : "[REMOVED]"

AccessControlManager acm = session.accessControlManager

int pagesVisited = 0
int cugsFound    = 0
int cugsRemoved  = 0
int authFound    = 0
int authRemoved  = 0
int pending      = 0
List<String> errors = []

def hasMixin = { Node n, String mixin ->
    n.mixinNodeTypes*.name.contains(mixin)
}

def processCug = { Node target ->
    String path = target.path

    if (target.hasNode(CUG_NODE)) {
        def policies = acm.getPolicies(path).findAll { it instanceof PrincipalSetPolicy }

        if (policies) {
            policies.each { PrincipalSetPolicy policy ->
                cugsFound++
                String principals = policy.principals*.name.sort().join(", ")
                println "${TAG} CUG at ${path} -> principals: [${principals}]"

                if (!DRY_RUN) {
                    acm.removePolicy(path, policy)
                    cugsRemoved++
                    pending++
                }
            }
        } else {
            println "[WARN] ${path} has ${CUG_NODE} but the AccessControlManager returns no CUG policy " +
                    "(path outside cugSupportedPaths or CUG disabled?)"
        }
    }

    // Clean up the rep:CugMixin mixin if no policy is left
    if (!DRY_RUN && hasMixin(target, CUG_MIXIN) && !target.hasNode(CUG_NODE)) {
        try {
            target.removeMixin(CUG_MIXIN)
            pending++
        } catch (Exception e) {
            println "[INFO] Could not remove ${CUG_MIXIN} from ${path}: ${e.message}"
        }
    }
}

def processAuthRequirement = { Node target ->
    String path = target.path
    boolean hasAuthMixin = hasMixin(target, AUTH_MIXIN)
    boolean hasLoginPath = target.hasProperty(LOGIN_PATH)

    if (!hasAuthMixin && !hasLoginPath) return

    authFound++
    String loginPath = hasLoginPath ? target.getProperty(LOGIN_PATH).string : "-"

    if (!INCLUDE_AUTH_REQUIREMENT) {
        println "[INFO] Authentication Requirement at ${path} (loginPath: ${loginPath}) -> left untouched"
        return
    }

    println "${TAG} Authentication Requirement at ${path} (loginPath: ${loginPath})"
    if (!DRY_RUN) {
        if (hasLoginPath) target.getProperty(LOGIN_PATH).remove()
        if (hasAuthMixin) target.removeMixin(AUTH_MIXIN)
        authRemoved++
        pending++
    }
}

def processTarget = { Node target ->
    processCug(target)
    processAuthRequirement(target)
}

def walk
walk = { Node pageNode ->
    pagesVisited++
    try {
        processTarget(pageNode)
        if (pageNode.hasNode("jcr:content")) {
            processTarget(pageNode.getNode("jcr:content"))
        }
    } catch (Exception e) {
        String msg = "${pageNode.path}: ${e.class.simpleName} - ${e.message}"
        errors << msg
        println "[ERROR] ${msg}"
    }

    if (!DRY_RUN && pending >= BATCH_SIZE) {
        session.save()
        println "[SAVE] Saved ${pending} changes"
        pending = 0
    }

    pageNode.nodes.each { Node child ->
        if (child.isNodeType("cq:Page")) walk(child)
    }
}

// ===================== EXECUTION =====================
if (!session.nodeExists(ROOT_PATH)) {
    println "[ERROR] Path does not exist: ${ROOT_PATH}"
    return
}

println "Root: ${ROOT_PATH} | DRY_RUN: ${DRY_RUN} | INCLUDE_AUTH_REQUIREMENT: ${INCLUDE_AUTH_REQUIREMENT}"
println "-" * 80

walk(session.getNode(ROOT_PATH))

if (DRY_RUN) {
    session.refresh(false)
} else if (pending > 0) {
    session.save()
    println "[SAVE] Saved ${pending} changes"
}

println "-" * 80
println "Pages visited:                      ${pagesVisited}"
println "CUGs found:                         ${cugsFound}"
println "CUGs removed:                       ${cugsRemoved}"
println "Authentication Requirements found:   ${authFound}"
println "Authentication Requirements removed: ${authRemoved}"
println "Errors:                             ${errors.size()}"
if (DRY_RUN) println "DRY-RUN mode: nothing was modified."
