package cn.onetap.checkin.platform

import cn.onetap.checkin.core.*
import cn.onetap.checkin.core.Target
import org.json.JSONObject
import java.io.IOException
import kotlin.random.Random

/** One liked thread per account/forum/local day. Sent writes are checkpointed before network I/O. */
internal class TiebaLikeTask(
    private val store: StateStore?,
    private val request: (String, Map<String,String>) -> JSONObject,
    private val choose: (Int) -> Int = { Random.nextInt(it) },
    private val pace: (String) -> Unit = { },
    private val pause: (Long) -> Unit = { Thread.sleep(it) }
) {
    companion object {
        const val TARGET_PREFIX = "tieba:like:"
        private const val MAX_CANDIDATES = 10
        private const val MAX_UNLIKES = 1
        private const val MAX_LIKES = 2
        private const val SELECTED = "selected"
        private const val UNLIKE_SENT = "unlike_sent"
        private const val LIKE_SENT = "like_sent"
        private const val COMPLETE = "complete"
        private const val UNCONFIRMED = "点赞结果未确认，请稍后重试"

        fun target(owner: String, forumId: String, forumName: String, available: Boolean = true) =
            Target("$TARGET_PREFIX$forumId", "daily-like", if(available) "${forumName}吧 · 每日随机点赞一帖" else "每日随机点赞一帖（尚未关注贴吧）", bound=available,
                metadata=mapOf("ownerUserId" to owner, "forumId" to forumId, "forumName" to forumName,
                    "defaultEnabled" to "false", "resetZone" to "Asia/Shanghai", "resetHour" to "0",
                    "resetVerified" to "false", "resetEvidence" to "工具本地每账号每吧每日限一帖；平台精确重置时间未确认"))
    }

    private data class Context(val accountId: String, val target: Target, val period: String)
    private sealed interface Checkpoint
    private data class RestartSelection(val unlikes: Int, val repairUsed: Boolean = false) : Checkpoint
    private data class Step(val post: TiebaLikeCodec.Post, val stage: String, val likes: Int, val unlikes: Int,
        val cuid: String, val repairUsed: Boolean = false) : Checkpoint {
        fun values() = mapOf("threadId" to post.threadId, "forumId" to post.forumId, "forumName" to post.forumName,
            "stage" to stage, "likeAttempts" to likes.toString(), "unlikeAttempts" to unlikes.toString(), "cuid" to cuid,
            "agreeProtocol" to "obj_type", "repairUsed" to repairUsed.toString())
    }
    private data class Candidate(val post: TiebaLikeCodec.Post, val liked: Boolean)

    private fun context(owner: String, target: Target): Context {
        val forumId=target.metadata["forumId"].orEmpty(); val name=target.metadata["forumName"].orEmpty()
        if (target.id != "$TARGET_PREFIX$forumId" || forumId.toLongOrNull()?.let { it>0 }!=true || name.isBlank() || name.any { it.code<32 } ||
            target.type != "daily-like" || target.metadata["ownerUserId"] != owner)
            throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        val state = store?.read() ?: throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        val account = state.accounts.singleOrNull { it.platform == Platform.TIEBA && it.userId == owner }
            ?: throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        return Context(account.id,target,Rules.period(target))
    }

    private fun checkpoint(context: Context): Checkpoint? {
        val matches = store!!.read().checkpoints.filter { it.accountId==context.accountId && it.targetId==context.target.id && it.period==context.period }
        if (matches.isEmpty()) return null
        if (matches.size != 1) throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        val value = matches.single().values
        val forumId = value["forumId"].orEmpty()
        if (forumId!=context.target.metadata["forumId"]) throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        // 0.5.15 could save this marker with no post, or attach it to an abandoned selection.
        val exhausted = value["selectionExhausted"]=="true"
        if (exhausted && value.keys==setOf("selectionExhausted","forumId")) return RestartSelection(0)

        val threadId=value["threadId"].orEmpty(); val name=value["forumName"].orEmpty()
        val stage=value["stage"].orEmpty(); val likes=value["likeAttempts"]?.toIntOrNull()
        val unlikes=value["unlikeAttempts"]?.toIntOrNull(); val cuid=value["cuid"].orEmpty()
        val protocol=value["agreeProtocol"] ?: "legacy"
        val repair=when(value["repairUsed"]) { null,"false" -> false; "true" -> true; else -> null }
        // Accept historical attempt counts without granting any new retry budget.
        val valid = threadId.toLongOrNull()?.let { it>0 }==true && name.isNotBlank() &&
            protocol in setOf("legacy","obj_type") && repair!=null && (protocol!="legacy" || !repair) &&
            likes!=null && likes in 0..(if(repair==true) 3 else 2) &&
            unlikes!=null && unlikes in 0..(if(repair==true) 2 else 1) && !(likes==3 && unlikes==2) &&
            TiebaLikeCodec.validCuid(cuid) && when (stage) {
                SELECTED -> likes==0 && unlikes==0 && !repair
                UNLIKE_SENT -> likes==0 && unlikes>0
                LIKE_SENT,COMPLETE -> likes>0
                else -> false
            }
        if (!valid) throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        if ("selectionExhausted" in value) {
            if (exhausted && stage in setOf(SELECTED,UNLIKE_SENT) && threadId in value["excludedThreadIds"].orEmpty().split(','))
                return RestartSelection(unlikes!!,repair!!)
            throw AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED)
        }
        return Step(TiebaLikeCodec.Post(threadId,forumId,name),stage,likes!!,unlikes!!,cuid,repair!!)
    }

    private fun save(context: Context, step: Step): Step {
        store!!.update { old ->
            if (old.accounts.none { it.id==context.accountId && it.platform==Platform.TIEBA && it.userId==context.target.metadata["ownerUserId"] })
                throw AdapterException(TaskStatus.EXPIRED,"登录已失效，请重新登录")
            val checkpoint=TaskCheckpoint(context.accountId,context.target.id,context.period,step.values())
            old.copy(checkpoints=old.checkpoints.filterNot { it.accountId==context.accountId && it.targetId==context.target.id && it.period==context.period }+checkpoint)
        }
        return step
    }

    private fun read(owner: String, bduss: String, post: TiebaLikeCodec.Post): Boolean =
        TiebaLikeCodec.liked(
            request("/c/f/pb/page",TiebaLikeCodec.readFields(bduss)+mapOf("kz" to post.threadId,"pn" to "1","rn" to "2","r" to "0","lz" to "0")),owner,post)

    private fun readCandidate(owner: String, bduss: String, post: TiebaLikeCodec.Post): Candidate? =
        try {
            Candidate(post,read(owner,bduss,post))
        } catch(e: AdapterException) {
            if (TiebaLikeCodec.explicitIdentityMismatch(e) || TiebaLikeCodec.unavailableCandidate(e) ||
                TiebaLikeCodec.unidentifiedForumCandidate(e) || TiebaLikeCodec.dislikedCandidate(e)) null
            else throw selectionError(e)
        }

    private fun selectionError(error: AdapterException): AdapterException =
        if (error.status==TaskStatus.UNKNOWN) AdapterException(TaskStatus.UNKNOWN,UNCONFIRMED,error.diagnostic) else error

    private fun select(owner: String, bduss: String, forum: Target, rejected: TiebaLikeCodec.Post?): Candidate? {
        val id=forum.metadata.getValue("forumId"); val name=forum.metadata.getValue("forumName")
        val posts=try {
            val body=request("/c/f/frs/page",TiebaLikeCodec.candidateFields(bduss,name))
            TiebaLikeCodec.posts(body,owner,id,name).filterNot { it.threadId==rejected?.threadId }
        } catch(e: AdapterException) {
            throw selectionError(e)
        }
        if (posts.isEmpty()) return null
        val alreadyChecked=if (rejected==null) 0 else 1
        val checks=minOf(MAX_CANDIDATES-alreadyChecked,posts.size)
        val start=choose(posts.size)
        repeat(checks) { offset ->
            val post=posts[(start+offset)%posts.size]
            readCandidate(owner,bduss,post)?.let { return it }
        }
        if (alreadyChecked+checks==MAX_CANDIDATES)
            throw AdapterException(TaskStatus.UNKNOWN,"${name}吧暂无可用帖子，请稍后重试")
        return null
    }

    private fun complete(context: Context, step: Step): TaskResult {
        save(context,step.copy(stage=COMPLETE))
        return TaskResult(TaskStatus.SUCCESS,"${step.post.forumName}吧点赞成功")
    }
    private fun already() = TaskResult(TaskStatus.ALREADY,"今日已点赞")
    private fun unconfirmed(diagnostic: String = "") = TaskResult(TaskStatus.UNKNOWN,UNCONFIRMED,diagnostic)

    fun query(owner: String, bduss: String, target: Target): TaskResult? {
        val context=context(owner,target)
        val step=checkpoint(context) as? Step ?: return null
        return when (step.stage) {
            COMPLETE -> already()
            LIKE_SENT -> confirm(context,owner,bduss,step,delays=listOf(0L))
            else -> TaskResult(TaskStatus.PENDING,"")
        }
    }

    fun execute(owner: String, bduss: String, tbs: String, target: Target, forums: List<Target>): TaskResult {
        val context=context(owner,target)
        val saved=checkpoint(context)
        val previous=saved as? Step
        if (previous?.stage==COMPLETE) return already()
        val forum=forums.singleOrNull { it.type=="forum" && it.bound && it.id=="tieba:forum:${target.metadata["forumId"]}" &&
            it.metadata["forumId"]==target.metadata["forumId"] && it.metadata["ownerUserId"]==owner }
            ?: return unconfirmed()
        if (forum.metadata["forumName"].isNullOrBlank()) return unconfirmed()
        var diagnostic=""
        val step=if (previous?.stage==LIKE_SENT) {
            val result=confirm(context,owner,bduss,previous)
            if (result.status!=TaskStatus.UNKNOWN || previous.likes>=MAX_LIKES) return result
            previous
        } else if (previous?.stage==UNLIKE_SENT) {
            // A restart after an unlike goes straight to a same-thread like.
            previous
        } else {
            val verified=previous?.let { readCandidate(owner,bduss,it.post) }
            val candidate=verified ?: select(owner,bduss,forum,previous?.post) ?: return unconfirmed()
            val restart=saved as? RestartSelection
            val selected=previous?.takeIf { verified!=null } ?: Step(candidate.post,SELECTED,0,restart?.unlikes ?: 0,
                TiebaLikeCodec.newCuid(),repairUsed=restart?.repairUsed ?: false)
            if (candidate.liked) {
                if (selected.unlikes>=MAX_UNLIKES) return unconfirmed()
                pace(owner)
                val sent=save(context,selected.copy(stage=UNLIKE_SENT,unlikes=selected.unlikes+1))
                diagnostic=write(bduss,tbs,sent,undo=true)
                // op_type=0 sets the like, so there is no need to observe the unlike first.
                pause(1500L)
                sent
            } else selected
        }
        if (step.likes>=MAX_LIKES) return unconfirmed()
        pace(owner)
        val sent=save(context,step.copy(stage=LIKE_SENT,likes=step.likes+1))
        val likeDiagnostic=write(bduss,tbs,sent,undo=false)
        return confirm(context,owner,bduss,sent,likeDiagnostic.ifEmpty { diagnostic })
    }

    private fun write(bduss: String, tbs: String, step: Step, undo: Boolean): String =
        try {
            TiebaLikeCodec.requireSuccess(request("/c/c/agree/opAgree",TiebaLikeCodec.writeFields(bduss,tbs,step.post,step.cuid,undo)),"点赞")
            ""
        } catch(e: IOException) {
            if (Thread.currentThread().isInterrupted) throw e
            "exception=${e.javaClass.simpleName}"
        } catch(e: AdapterException) {
            if (e.status!=TaskStatus.UNKNOWN || Thread.currentThread().isInterrupted) throw e
            e.diagnostic
        }

    private fun confirm(context: Context, owner: String, bduss: String, step: Step, writeDiagnostic: String = "",
        delays: List<Long> = listOf(0L,800L,1500L)): TaskResult {
        var diagnostic=writeDiagnostic
        for (delay in delays) {
            if (delay>0) pause(delay)
            val liked=try {
                read(owner,bduss,step.post)
            } catch(e: IOException) {
                if (Thread.currentThread().isInterrupted) throw e
                if (diagnostic.isEmpty()) diagnostic="exception=${e.javaClass.simpleName}"
                false
            } catch(e: AdapterException) {
                if (e.status!=TaskStatus.UNKNOWN || Thread.currentThread().isInterrupted) throw e
                if (diagnostic.isEmpty()) diagnostic=e.diagnostic
                false
            }
            if (liked) return complete(context,step)
        }
        return unconfirmed(diagnostic)
    }
}
