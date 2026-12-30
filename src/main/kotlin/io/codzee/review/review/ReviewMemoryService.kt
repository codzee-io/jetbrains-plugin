package io.codzee.review.review

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import io.codzee.review.api.Scope
import java.nio.file.Path

private const val CONSENT_KEY = "codzee.agreedToSendChanges"

fun forgetConsent() = PropertiesComponent.getInstance().unsetValue(CONSENT_KEY)

/** Kept in the project's workspace file, which isn't shared. Never code, diffs or findings. */
@Service(Service.Level.PROJECT)
@State(name = "CodzeeReviews", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ReviewMemoryService : PersistentStateComponent<ReviewMemoryService.Stored>, ReviewMemory {
    class Stored {
        var reviews: MutableMap<String, StoredReview> = mutableMapOf()
        var scopes: MutableMap<String, String> = mutableMapOf()
    }

    class StoredReview {
        var id: String = ""
        var requestHash: String = ""
        var scope: String = ""
        var time: Long = 0

        /** A hash for each file; empty for a deleted one. */
        var files: MutableMap<String, String> = mutableMapOf()
    }

    private var reviews = mapOf<String, SavedReview>()
    private var scopes = mapOf<String, Scope>()

    @Synchronized override fun getState() = Stored().also { s ->
        reviews.forEach { (root, r) ->
            s.reviews[root] = StoredReview().apply {
                id = r.id
                requestHash = r.requestHash
                scope = r.scope.wire
                time = r.time
                files = r.files.mapValuesTo(mutableMapOf()) { it.value.orEmpty() }
            }
        }
        scopes.mapValuesTo(s.scopes) { it.value.wire }
    }

    @Synchronized override fun loadState(state: Stored) {
        reviews = state.reviews.filterValues { it.id.isNotEmpty() }.mapValues { (_, r) ->
            SavedReview(r.id, r.requestHash, scopeOf(r.scope), r.time, r.files.mapValues { it.value.ifEmpty { null } })
        }
        scopes = state.scopes.mapValues { scopeOf(it.value) }
    }

    override var consented: Boolean
        get() = PropertiesComponent.getInstance().getBoolean(CONSENT_KEY)
        set(value) = PropertiesComponent.getInstance().setValue(CONSENT_KEY, value)

    @Synchronized override fun last(root: Path) = reviews[root.toString()]
    @Synchronized override fun save(root: Path, review: SavedReview) { reviews = reviews + (root.toString() to review) }
    @Synchronized override fun forget() { reviews = emptyMap() }
    @Synchronized override fun scope(root: Path) = scopes[root.toString()] ?: Scope.ALL
    @Synchronized override fun setScope(root: Path, scope: Scope) { scopes = scopes + (root.toString() to scope) }

    private fun scopeOf(wire: String) = Scope.entries.firstOrNull { it.wire == wire } ?: Scope.ALL
}
