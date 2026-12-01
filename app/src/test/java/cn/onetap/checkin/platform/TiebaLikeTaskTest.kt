package cn.onetap.checkin.platform

import cn.onetap.checkin.core.*
import cn.onetap.checkin.core.Target
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** Synthetic protocol fixtures only: no real account credentials or network requests. */
class TiebaLikeTaskTest {
    private val uid="100";private val bduss="synthetic-session";private val tbs="0123456789abcdef0123456789"
    private val noCandidate=TaskResult(TaskStatus.INELIGIBLE,"最近的帖子你都赞过了","tieba like no unliked candidate")
    private val target=TiebaLikeTask.target(uid,"10","测试")
    private val forum=Target("tieba:forum:10","forum","测试吧",metadata=mapOf("ownerUserId" to uid,"forumId" to "10","forumName" to "测试"))
    private val account=Account("account-main",Platform.TIEBA,uid,"测试账号","主账号",bduss,listOf(forum,target),setOf(target.id))
    private class MemoryStore(var state: AppState):StateStore {
        override fun read()=state
        override fun update(change:(AppState)->AppState):AppState { state=change(state);return state }
    }
    private inner class Api(private val owner:String=uid,private val candidateThread:String="20",initialForum:String="10") {
        val likedThreads=mutableSetOf<String>()
        var liked: Boolean
            get()=candidateThread in likedThreads
            set(value) { if(value) likedThreads.add(candidateThread) else likedThreads.remove(candidateThread) }
        var changeOnWrite=true
        var timeoutOnLike=false
        var unknownRead=false
        var writeError: Int?=null
        var responseOwner=owner
        var responseForum=initialForum
        var candidateThreads=listOf(candidateThread)
        var laterPages=emptyMap<String,List<String>>()
        var onRead:((JSONObject,Map<String,String>)->Unit)?=null
        var onCandidates:(()->Unit)?=null
        var onWrite:(()->Unit)?=null
        val writes=mutableListOf<Map<String,String>>()
        val reads=mutableListOf<Map<String,String>>()
        val pages=mutableListOf<String>()
        fun call(path:String,fields:Map<String,String>):JSONObject {
            assertEquals(bduss,fields["BDUSS"])
            return when(path) {
                "/c/f/frs/page" -> {
                    val pn=fields.getValue("pn")
                    pages+=pn
                    assertEquals("10",fields["rn"])
                    assertEquals("15",fields["rn_need"])
                    onCandidates?.invoke()
                    val threads=if(pn=="0") candidateThreads else laterPages[pn].orEmpty()
                    JSONObject().put("error_code",0).put("user",user()).put("forum",JSONObject().put("id",responseForum))
                        .put("thread_list",JSONArray().apply {threads.forEach {put(JSONObject().put("id",it).put("tid",it).put("fid",responseForum))}})
                }
                "/c/f/pb/page" -> {
                    reads+=fields
                    JSONObject().put("error_code",0).put("user",user()).put("forum",JSONObject().put("id",responseForum))
                        .put("thread",JSONObject().put("id",fields["kz"]).put("agree",JSONObject().apply {
                            if(!unknownRead)put("has_agree",if(fields["kz"] in likedThreads)1 else 0)
                        }))
                        .also {onRead?.invoke(it,fields)}
                }
                "/c/c/agree/opAgree" -> {
                    onWrite?.invoke();writes+=fields
                    assertEquals("2",fields["agree_type"]);assertEquals("3",fields["obj_type"]);assertEquals("0",fields["post_id"])
                    assertEquals("0",fields["op_type"])
                    assertFalse(fields.containsKey("content_type"))
                    assertEquals(TiebaLikeCodec.WRITE_VERSION,fields["_client_version"])
                    assertTrue(TiebaLikeCodec.validCuid(fields.getValue("cuid")))
                    writeError?.let { return JSONObject().put("error_code",it).put("error_msg","synthetic rejection") }
                    if(changeOnWrite)likedThreads.add(fields.getValue("thread_id"))
                    if(timeoutOnLike)throw IOException("synthetic timeout")
                    JSONObject().put("error_code",0)
                }
                else -> error("Unexpected endpoint")
            }
        }
        private fun user()=JSONObject().put("is_login",1).put("id",responseOwner)
    }
    private fun task(store:MemoryStore,api:Api,pause:(Long)->Unit={})=TiebaLikeTask(store,api::call,{0},pause=pause)
    @Test fun likeSharesTheFiveSecondAccountPaceWithForumSign() {
        var now=0L
        val waits=mutableListOf<Long>()
        val adapter=TiebaAdapter(null,object:TiebaTransport {
            override fun get(url:String,headers:Map<String,String>):JSONObject=error("unused")
            override fun postForm(url:String,fields:Map<String,String>,headers:Map<String,String>):JSONObject=error("unused")
        },pause={waits+=it;now+=it},clock={now})
        val store=MemoryStore(AppState(accounts=listOf(account)))
        val api=Api().apply {
            liked=true
            laterPages=mapOf("2" to listOf("21"))
        }
        val detailTimes=mutableListOf<Long>()
        api.onRead={_,_ -> detailTimes+=now}
        adapter.paceWrites(uid) // A preceding forum sign shares the very same account throttle.
        val task=TiebaLikeTask(store,api::call,{0},adapter::paceWrites)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(List(5) {5000L},waits)
        assertEquals(listOf(5000L,10000L,15000L,25000L),detailTimes)
        assertEquals(1,api.writes.size)
    }
    private fun checkpoint(stage:String,likes:Int=0,unlikes:Int=0,accountId:String=account.id,period:String=Rules.period(target)) =
        TaskCheckpoint(accountId,target.id,period,mapOf("threadId" to "20","forumId" to "10","forumName" to "测试","stage" to stage,
            "likeAttempts" to "$likes","unlikeAttempts" to "$unlikes","cuid" to "06C7F37D41256F25FABA97B885DB6EFB|VAPUDW7TA"))
    private fun expectStatus(status:TaskStatus,action:()->Unit) {
        try {action();fail("Expected adapter exception")}catch(error:AdapterException){assertEquals(status,error.status)}
    }
    private fun rejection(diagnostic:String="error_code=300000") = Record(accountId=account.id,platform=Platform.TIEBA,
        accountLabel="测试账号",targetId=target.id,task=target.label,period=Rules.period(target),status=TaskStatus.UNKNOWN,
        message="synthetic rejection",diagnostic=diagnostic)

    @Test fun cuidMatchesIndependentUpstreamCryptoVector() {
        // aiotieba tests/test_crypto.py, commit a5472bef. Not generated by this implementation.
        assertEquals("06C7F37D41256F25FABA97B885DB6EFB|VAPUDW7TA",TiebaLikeCodec.cuid("6723280942424242"))
        assertTrue(TiebaLikeCodec.validCuid(TiebaLikeCodec.newCuid()))
        assertEquals(0x02CC5D05,TiebaLikeCodec.xxHash32(byteArrayOf()))
        assertEquals(0x32D153FF,TiebaLikeCodec.xxHash32("abc".toByteArray()))
    }
    @Test fun opAgreeWireFieldsMatchOriginalAndroidContractAndIndependentSignatures() {
        // Original MiniTiebaApi.opAgreeFlow@2885b2aa uses obj_type=3 for a thread.
        // Expected MD5s independently calculated by .NET over the documented raw field string.
        val post=TiebaLikeCodec.Post("20","10","测试")
        val fields=TiebaLikeCodec.writeFields(bduss,tbs,post,"06C7F37D41256F25FABA97B885DB6EFB|VAPUDW7TA")
        assertEquals("3",fields["obj_type"]);assertEquals("0",fields["op_type"]);assertFalse(fields.containsKey("content_type"))
        assertEquals("86fa87b7a11be5c06b124dadf4ed6c15",TiebaAdapter.signedFields(fields)["sign"])
    }
    @Test fun explicit300000RejectionNeverCompletesOrChangesTheSelectedThread() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {writeError=300000}
        val task=task(store,api)
        expectStatus(TaskStatus.UNKNOWN){task.execute(uid,bduss,tbs,target,listOf(forum))}
        assertEquals("like_sent",store.state.checkpoints.single().values["stage"])
        assertEquals("1",store.state.checkpoints.single().values["likeAttempts"])
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        expectStatus(TaskStatus.UNKNOWN){task.execute(uid,bduss,tbs,target,listOf(forum))}
        assertEquals(TaskStatus.UNKNOWN,task.query(uid,bduss,target)?.status)
        assertEquals(2,api.writes.size);assertEquals(setOf("20"),api.writes.map {it["thread_id"]}.toSet())
        assertEquals("like_sent",store.state.checkpoints.single().values["stage"])
        assertFalse(api.liked)
    }
    @Test fun legacy300000AtOldLikeLimitGetsOnlyOneCorrectedWriteOnTheSameThread() {
        val store=MemoryStore(AppState(listOf(account),records=listOf(rejection(),rejection("").copy(status=TaskStatus.RUNNING)),checkpoints=listOf(checkpoint("like_sent",likes=2))))
        val api=Api();val task=task(store,api)
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        api.onWrite={ val saved=store.state.checkpoints.single().values
            assertEquals("obj_type",saved["agreeProtocol"]);assertEquals("true",saved["repairUsed"]);assertEquals("3",saved["likeAttempts"]) }
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("20"),api.writes.map {it["thread_id"]})
        assertEquals(TaskStatus.ALREADY,task.query(uid,bduss,target)?.status)
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun legacyUnknownTimeoutOrAnotherTaskRejectionCannotRequestRepairBudget() {
        val prior=checkpoint("like_sent",likes=2)
        for(records in listOf(emptyList(),listOf(rejection("exception=SocketTimeoutException")),
            listOf(rejection("error_code=3000000")),listOf(rejection().copy(targetId="tieba:like:11")),
            listOf(rejection().copy(accountId="another-account")),listOf(rejection().copy(period="2000-01-01")),
            listOf(rejection(),rejection("exception=IOException")))) {
            val store=MemoryStore(AppState(listOf(account),records=records,checkpoints=listOf(prior)))
            val api=Api();val task=task(store,api)
            assertEquals(TaskStatus.UNKNOWN,task.query(uid,bduss,target)?.status)
            assertEquals(TaskStatus.UNKNOWN,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
            assertTrue(api.writes.isEmpty());assertEquals("20",store.state.checkpoints.single().values["threadId"])
        }
    }
    @Test fun correctedProtocolAndUsedRepairNeverGetAnotherBudgetEvenAfter300000() {
        val newProtocol=checkpoint("like_sent",likes=2).let {it.copy(values=it.values+mapOf("agreeProtocol" to "obj_type","repairUsed" to "false"))}
        val used=checkpoint("like_sent",likes=3).let {it.copy(values=it.values+mapOf("agreeProtocol" to "obj_type","repairUsed" to "true"))}
        for(prior in listOf(newProtocol,used)) {
            val store=MemoryStore(AppState(listOf(account),records=listOf(rejection()),checkpoints=listOf(prior)))
            val api=Api();val task=task(store,api)
            assertEquals(TaskStatus.UNKNOWN,task.query(uid,bduss,target)?.status)
            assertEquals(TaskStatus.UNKNOWN,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
            assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun freshTaskIsOptInAndQueryDoesNotPretendYesterdaysLikeIsToday() {
        assertEquals("false",target.metadata["defaultEnabled"])
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {liked=true}
        assertNull(task(store,api).query(uid,bduss,target))
        assertTrue(api.reads.isEmpty());assertTrue(api.writes.isEmpty())
        assertFalse(TiebaLikeTask.target(uid,"none","",false).bound)
    }
    @Test fun unlikedThreadGetsExactlyOneLikeAndCheckpointsBeforeWrite() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api()
        api.onWrite={ assertEquals("like_sent",store.state.checkpoints.single().values["stage"]);assertEquals("1",store.state.checkpoints.single().values["likeAttempts"]) }
        val task=task(store,api)
        val result=task.execute(uid,bduss,tbs,target,listOf(forum))
        assertEquals(TaskStatus.SUCCESS,result.status);assertEquals("",result.experienceState)
        assertEquals(listOf("0"),api.writes.map {it["op_type"]});assertEquals("complete",store.state.checkpoints.single().values["stage"])
        assertEquals(TaskStatus.ALREADY,task.query(uid,bduss,target)?.status)
        assertEquals("",task.query(uid,bduss,target)?.experienceState)
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun selectionSkipsLikedAndDislikedThreads() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            liked=true
            candidateThreads=listOf("20","21","22")
            onRead={body,fields -> if(fields["kz"]=="21")body.getJSONObject("thread").getJSONObject("agree").put("agree_type",5)}
        }
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("22"),api.writes.map {it["thread_id"]})
        assertEquals(listOf("20","21","22","22","22"),api.reads.map {it["kz"]})
        assertTrue(api.liked)
    }
    @Test fun secondPageFindsUnlikedThreadWithoutRereadingFirstPageCandidates() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            candidateThreads=(20..29).map {it.toString()}
            likedThreads.addAll(candidateThreads)
            laterPages=mapOf("2" to listOf("29","30"),"3" to listOf("31"))
        }
        api.onWrite={
            assertEquals("30",store.state.checkpoints.single().values["threadId"])
            assertEquals("like_sent",store.state.checkpoints.single().values["stage"])
        }
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("0","2"),api.pages)
        assertEquals((20..29).map {it.toString()}+List(3) {"30"},api.reads.map {it["kz"]})
        assertEquals(listOf("30"),api.writes.map {it["thread_id"]})
    }
    @Test fun threeLikedPagesAreIneligibleAndReusedWithoutRequestsAfterRestart() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            candidateThreads=(20..29).map {it.toString()}
            laterPages=mapOf("2" to (30..39).map {it.toString()},"3" to (40..49).map {it.toString()},"4" to listOf("50"))
            likedThreads.addAll((20..49).map {it.toString()})
        }
        val result=task(store,api).execute(uid,bduss,tbs,target,listOf(forum))
        assertEquals(noCandidate,result)
        val saved=store.state.checkpoints.single()
        assertEquals(Rules.period(target),saved.period)
        val restarted=task(MemoryStore(store.state),api)
        assertEquals(result,restarted.query(uid,bduss,target))
        assertEquals(result,restarted.execute(uid,bduss,tbs,target,listOf(forum)))
        assertNull(task(MemoryStore(store.state.copy(checkpoints=listOf(saved.copy(period="earlier")))),api).query(uid,bduss,target))
        assertEquals(listOf("0","2","3"),api.pages)
        assertEquals((20..49).map {it.toString()},api.reads.map {it["kz"]})
        assertTrue(api.writes.isEmpty())
    }
    @Test fun likeTimeoutIsReconciledWithReadAndNeverSwitchesThread() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {timeoutOnLike=true}
        val task=task(store,api)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals("complete",store.state.checkpoints.single().values["stage"])
        assertEquals(TaskStatus.ALREADY,task.query(uid,bduss,target)?.status)
        assertEquals(1,api.writes.size)
        assertEquals(TaskStatus.ALREADY,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun interruptedUnlikeResumesOnlyAfterReadConfirmsUnliked() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("unlike_sent",unlikes=1))))
        val api=Api().apply {onCandidates={fail("must restore the original like")}}
        val task=task(store,api)
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("0"),api.writes.map {it["op_type"]})
        assertEquals(listOf("20"),api.writes.map {it["thread_id"]})
    }
    @Test fun interruptedUnlikeOnStillLikedThreadExcludesItAndLikesAnother() {
        val old=checkpoint("unlike_sent",unlikes=1)
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(old)))
        val api=Api().apply {
            liked=true
            candidateThreads=listOf("20","21")
            onCandidates={
                val saved=store.state.checkpoints.single().values
                assertEquals("unlike_sent",saved["stage"])
                assertEquals("20",saved["excludedThreadIds"])
                assertEquals("1",saved["replacementCount"])
            }
        }
        assertEquals(TaskStatus.PENDING,task(store,api).query(uid,bduss,target)?.status)
        assertEquals(old,store.state.checkpoints.single())
        api.reads.clear()
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        assertEquals(listOf("20","21","21","21"),api.reads.map {it["kz"]})
        assertTrue(api.liked)
    }
    @Test fun replacementLimitIsPersistedThroughFailedSearches() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("unlike_sent",unlikes=1))))
        val api=Api().apply {liked=true}
        var searches=0
        api.onCandidates={searches++;throw IOException("synthetic timeout")}
        repeat(2) {
            assertThrows(IOException::class.java) { task(store,api).execute(uid,bduss,tbs,target,listOf(forum)) }
        }
        api.candidateThreads=listOf("20","21")
        val result=task(store,api).execute(uid,bduss,tbs,target,listOf(forum))
        assertEquals(TaskStatus.UNKNOWN,result.status)
        assertEquals("点赞结果未确认，请稍后重试",result.message)
        assertEquals("2",store.state.checkpoints.single().values["replacementCount"])
        assertEquals("20",store.state.checkpoints.single().values["excludedThreadIds"])
        assertEquals(2,searches)
        assertTrue(api.writes.isEmpty())
    }
    @Test fun replacementResumesTheSameSearchAfterCandidateBecomesLiked() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            liked=true
            laterPages=mapOf("2" to listOf("20","21"),"3" to listOf("21","22"))
            onRead={_,fields -> if(fields["kz"]=="21") likedThreads.add("21")}
        }
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("0","2","3"),api.pages)
        assertEquals(listOf("20","21","21","22","22","22"),api.reads.map {it["kz"]})
        assertEquals(listOf("22"),api.writes.map {it["thread_id"]})
        assertEquals("1",store.state.checkpoints.single().values["replacementCount"])
    }
    @Test fun secondReadCanConfirmDelayedLikeWithoutAnotherWrite() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {changeOnWrite=false}
        val waits=mutableListOf<Long>()
        val task=task(store,api) { waits+=it;api.liked=true }
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf(800L),waits)
        assertEquals(4,api.reads.size)
        assertEquals(1,api.writes.size)
    }
    @Test fun unconfirmedLikeNeverResendsAfterFalseOrFailedReads() {
        for(timeout in listOf(false,true)) {
            val store=MemoryStore(AppState(listOf(account)))
            val api=Api().apply {
                changeOnWrite=false
                timeoutOnLike=timeout
                onRead={_,_ -> if(writes.isNotEmpty() && reads.size==3)throw IOException("synthetic read failure")}
            }
            val waits=mutableListOf<Long>()
            val result=task(store,api,waits::add).execute(uid,bduss,tbs,target,listOf(forum))
            assertEquals(TaskStatus.UNKNOWN,result.status)
            assertEquals("点赞结果未确认，请稍后重试",result.message)
            assertEquals(listOf(800L,1500L),waits)
            assertEquals(5,api.reads.size)
            val resumed=task(store,api)
            assertEquals(TaskStatus.UNKNOWN,resumed.query(uid,bduss,target)?.status)
            assertEquals(TaskStatus.UNKNOWN,resumed.execute(uid,bduss,tbs,target,listOf(forum)).status)
            assertEquals(1,api.writes.size)
            api.liked=true
            assertEquals(TaskStatus.SUCCESS,resumed.query(uid,bduss,target)?.status)
            assertEquals("complete",store.state.checkpoints.single().values["stage"])
        }
    }
    @Test fun unknownReadNeverLeadsToMutation() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {unknownRead=true}
        expectStatus(TaskStatus.UNKNOWN){ task(store,api).execute(uid,bduss,tbs,target,listOf(forum)) }
        assertTrue(api.writes.isEmpty());assertTrue(store.state.checkpoints.isEmpty())
    }
    @Test fun candidateDetailIsVerifiedBeforeSelectionAndWrongForumCandidateIsSkippedWithoutWritingIt() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            candidateThreads=listOf("20","21")
            onRead={body,fields -> if(fields["kz"]=="20")body.getJSONObject("forum").put("id",11)}
        }
        api.onWrite={assertEquals("21",store.state.checkpoints.single().values["threadId"])}
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        assertEquals("21",store.state.checkpoints.single().values["threadId"])
        assertFalse(api.writes.any {it["thread_id"]=="20"})
    }
    @Test fun exactUnavailableDetailPairSkipsOnlyTheUnwrittenCandidateAndVerifiesItsReplacement() {
        for((code,message) in listOf(4 to "贴子可能已被删除",350008 to "该贴已被删除，请浏览其他贴子")) {
            val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
                candidateThreads=listOf("20","21")
                onRead={body,fields -> if(fields["kz"]=="20")body.put("error_code",code).put("error_msg",message).remove("thread")}
            }
            api.onWrite={assertEquals("21",store.state.checkpoints.single().values["threadId"])}
            assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
            assertEquals(listOf("20","21","21","21"),api.reads.map {it["kz"]})
            assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        }
    }
    @Test fun zeroPrimaryForumSkipsUnwrittenCandidateAndOnlyLikesNextVerifiedSameForumThread() {
        for(zero in listOf<Any>(0,0L,"0")) {
            val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
                candidateThreads=listOf("20","21")
                onRead={body,fields -> if(fields["kz"]=="20") {
                    body.getJSONObject("forum").put("id",zero)
                    body.getJSONObject("thread").put("fid",10)
                }}
            }
            api.onWrite={assertEquals("21",store.state.checkpoints.single().values["threadId"])}
            assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
            assertEquals(listOf("20","21","21","21"),api.reads.map {it["kz"]})
            assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
            assertEquals("complete",store.state.checkpoints.single().values["stage"])
        }
    }
    @Test fun zeroPrimaryForumIsNeverAcceptedByUsingRedundantForumOrOwnVote() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        for(liked in listOf(0,1)) {
            val body=JSONObject("""{"error_code":0,"user":{"id":100,"is_login":1},"forum":{"id":0},"thread":{"id":20,"fid":10,"agree":{"has_agree":$liked}}}""")
            try {TiebaLikeCodec.liked(body,uid,post);fail("zero forum must not prove a vote")}catch(error:AdapterException) {
                assertEquals(TaskStatus.UNKNOWN,error.status)
                assertEquals("tieba field=forum_id expected=10 actual=zero",error.diagnostic)
                assertTrue(TiebaLikeCodec.unidentifiedForumCandidate(error))
            }
        }
    }
    @Test fun savedUnwrittenZeroForumCandidateConsumesRepairBeforeSearchingAndKeepsOneLikeLimit() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        val api=Api().apply {
            candidateThreads=listOf("20","21")
            onRead={body,fields -> if(fields["kz"]=="20")body.getJSONObject("forum").put("id",0)}
            onCandidates={val saved=store.state.checkpoints.single().values
                assertEquals("20",saved["threadId"]);assertEquals("true",saved["candidateRepairUsed"])
                assertEquals("0",saved["likeAttempts"]);assertEquals("0",saved["unlikeAttempts"])
            }
        }
        val task=task(store,api)
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
        assertEquals("1",store.state.checkpoints.single().values["likeAttempts"])
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun exhaustedZeroForumCandidateRepairStaysConsumedAfterRestartAndChecksAtMostTenReplacements() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        var searches=0
        val api=Api().apply {
            candidateThreads=(20..32).map {it.toString()}
            onRead={body,_ -> body.getJSONObject("forum").put("id",0)}
            onCandidates={searches++;assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])}
        }
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals(11,api.reads.size)
        assertEquals((20..30).map {it.toString()},api.reads.map {it["kz"]})
        assertEquals(noCandidate,task(store,api).query(uid,bduss,target))
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals(11,api.reads.size);assertTrue(api.writes.isEmpty())
        assertEquals("20",store.state.checkpoints.single().values["threadId"])
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
    }
    @Test fun zeroPrimaryForumAfterSentLikeOrUnlikeNeverReplacesThreadOrResetsAttempts() {
        for(prior in listOf(checkpoint("like_sent",likes=1),checkpoint("unlike_sent",unlikes=1))) {
            val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(prior)));val api=Api().apply {
                onRead={body,_ -> body.getJSONObject("forum").put("id",0)}
                onCandidates={fail("write-sent thread must not be replaced")}
            }
            expectStatus(TaskStatus.UNKNOWN){task(store,api).query(uid,bduss,target)}
            expectStatus(TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            assertEquals(prior,store.state.checkpoints.single());assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun missingNullOrMalformedPrimaryForumCannotSkipOrRepairUnwrittenCandidate() {
        for(value in listOf<Any?>(null,JSONObject.NULL,-1,0.0,"00","-0","synthetic-secret",true)) {
            for(existing in listOf(false,true)) {
                val prior=checkpoint("selected")
                val store=MemoryStore(AppState(listOf(account),checkpoints=if(existing)listOf(prior) else emptyList()))
                var searches=0
                val api=Api().apply {
                    candidateThreads=listOf("20","21")
                    onRead={body,_ -> if(value==null)body.remove("forum") else body.getJSONObject("forum").put("id",value)}
                    onCandidates={searches++}
                }
                expectStatus(TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
                assertEquals(if(existing)0 else 1,searches);assertEquals(1,api.reads.size);assertTrue(api.writes.isEmpty())
                assertEquals(if(existing)listOf(prior) else emptyList<TaskCheckpoint>(),store.state.checkpoints)
            }
        }
    }
    @Test fun zeroPrimaryForumRecoveryRequiresExactUnknownDiagnosticWithPositiveExpectedForum() {
        val valid="tieba field=forum_id expected=10 actual=zero"
        assertTrue(TiebaLikeCodec.unidentifiedForumCandidate(AdapterException(TaskStatus.UNKNOWN,"fixture",valid)))
        for(status in TaskStatus.entries.filterNot {it==TaskStatus.UNKNOWN})
            assertFalse(TiebaLikeCodec.unidentifiedForumCandidate(AdapterException(status,"fixture",valid)))
        for(diagnostic in listOf(
            "tieba field=thread_id expected=20 actual=zero", "tieba field=redundant_fid expected=10 actual=zero",
            "tieba field=forum_id expected=0 actual=zero", "tieba field=forum_id expected=missing actual=zero",
            "tieba field=forum_id expected=10 actual=missing", "tieba field=forum_id expected=10 actual=invalid",
            "$valid synthetic-secret", " $valid"))
            assertFalse(TiebaLikeCodec.unidentifiedForumCandidate(AdapterException(TaskStatus.UNKNOWN,"fixture",diagnostic)))
    }
    @Test fun moreThanThreeUnavailableCandidatesContinueUntilOneVerifiedThreadGetsOneLike() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            candidateThreads=(20..25).map {it.toString()}
            onRead={body,fields -> if(fields.getValue("kz").toInt()<24)
                body.put("error_code",4).put("error_msg","贴子可能已被删除").remove("thread")}
        }
        api.onWrite={assertEquals("24",store.state.checkpoints.single().values["threadId"])}
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("20","21","22","23","24","24","24"),api.reads.map {it["kz"]})
        assertEquals(listOf("24"),api.writes.map {it["thread_id"]})
        assertEquals("complete",store.state.checkpoints.single().values["stage"])
        assertEquals("1",store.state.checkpoints.single().values["likeAttempts"])
    }
    @Test fun unavailableCandidateSearchChecksAtMostTenPerPageWithoutSelectingOrWritingRejectedThreads() {
        val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
            candidateThreads=(20..31).map {it.toString()}
            onRead={body,_ -> body.put("error_code",4).put("error_msg","贴子可能已被删除").remove("thread")}
        }
        val result=task(store,api).execute(uid,bduss,tbs,target,listOf(forum))
        assertEquals(noCandidate,result)
        assertEquals(listOf("0","2","3"),api.pages)
        assertEquals((20..29).map {it.toString()},api.reads.map {it["kz"]})
        assertTrue(api.writes.isEmpty());assertFalse(store.state.checkpoints.single().values.containsKey("threadId"))
    }
    @Test fun savedUnwrittenUnavailableThreadUsesOnlyOnePersistedCandidateRepairBudget() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        val api=Api().apply {
            candidateThreads=listOf("20","21")
            onRead={body,fields -> if(fields["kz"]=="20")body.put("error_code",4).put("error_msg","贴子可能已被删除").remove("thread")}
            onCandidates={val saved=store.state.checkpoints.single().values
                assertEquals("20",saved["threadId"]);assertEquals("true",saved["candidateRepairUsed"])
                assertEquals("0",saved["likeAttempts"]);assertEquals("0",saved["unlikeAttempts"])
            }
        }
        val task=task(store,api)
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun failedUnavailableRepairRemainsConsumedAfterRestart() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        var searches=0
        val api=Api().apply {
            candidateThreads=(20..32).map {it.toString()}
            onRead={body,_ -> body.put("error_code",4).put("error_msg","贴子可能已被删除").remove("thread")}
            onCandidates={searches++;assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])}
        }
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals(11,api.reads.size)
        assertEquals(noCandidate,task(store,api).query(uid,bduss,target))
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals(11,api.reads.size);assertTrue(api.writes.isEmpty())
        assertEquals("20",store.state.checkpoints.single().values["threadId"])
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
    }
    @Test fun unavailableDetailAfterAnySentWriteNeverReplacesThreadOrResetsAttempts() {
        for(prior in listOf(checkpoint("like_sent",likes=1),checkpoint("unlike_sent",unlikes=1))) {
            val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(prior)));val api=Api().apply {
                onRead={body,_ -> body.put("error_code",4).put("error_msg","贴子可能已被删除").remove("thread")}
                onCandidates={fail("write-sent thread must not be replaced")}
            }
            expectStatus(TaskStatus.UNKNOWN){task(store,api).query(uid,bduss,target)}
            expectStatus(TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            assertEquals(prior,store.state.checkpoints.single());assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun codeFourWithoutExactUnavailableMessageCannotSkipOrRepairAnUnwrittenCandidate() {
        for(message in listOf("","synthetic-secret","请求参数错误，请重试","贴子可能已被删除，请完成安全验证","请先登录")) {
            for(existing in listOf(false,true)) {
                val prior=checkpoint("selected")
                val store=MemoryStore(AppState(listOf(account),checkpoints=if(existing)listOf(prior) else emptyList()))
                var searches=0
                val api=Api().apply {
                    candidateThreads=listOf("20","21")
                    onRead={body,_ -> body.put("error_code",4).put("error_msg",message).remove("thread")}
                    onCandidates={searches++}
                }
                val expected=when(message) { "请先登录" -> TaskStatus.EXPIRED; "贴子可能已被删除，请完成安全验证" -> TaskStatus.MANUAL; else -> TaskStatus.UNKNOWN }
                expectStatus(expected){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
                assertEquals(if(existing)0 else 1,searches);assertEquals(1,api.reads.size);assertTrue(api.writes.isEmpty())
                assertEquals(if(existing)listOf(prior) else emptyList<TaskCheckpoint>(),store.state.checkpoints)
            }
        }
    }
    @Test fun candidateSearchChecksAtMostTenAndStopsOnMissingIdentityRatherThanGuessing() {
        for(missing in listOf(false,true)) {
            val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {
                candidateThreads=(20..31).map {it.toString()}
                onRead={body,_ -> if(missing)body.remove("forum") else body.getJSONObject("forum").put("id",11)}
            }
            if(missing) expectStatus(TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            else assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
            assertEquals(if(missing)1 else 10,api.reads.size)
            assertEquals(if(missing)listOf("0") else listOf("0","2","3"),api.pages)
            assertTrue(api.writes.isEmpty());assertEquals(if(missing)0 else 1,store.state.checkpoints.size)
        }
    }
    @Test fun oldUnwrittenMismatchedCandidateCanBeReplacedOnceWithVerifiedCandidateInSameForum() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        val api=Api().apply {
            candidateThreads=listOf("20","21")
            onRead={body,fields -> if(fields["kz"]=="20")body.getJSONObject("thread").put("id",99)}
            onCandidates={val saved=store.state.checkpoints.single().values
                assertEquals("20",saved["threadId"]);assertEquals("true",saved["candidateRepairUsed"])
                assertEquals("0",saved["likeAttempts"]);assertEquals("0",saved["unlikeAttempts"])
            }
        }
        val task=task(store,api)
        assertEquals(TaskStatus.PENDING,task.query(uid,bduss,target)?.status)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("21"),api.writes.map {it["thread_id"]})
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
        assertEquals("1",store.state.checkpoints.single().values["likeAttempts"])
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(1,api.writes.size)
    }
    @Test fun matchingExistingCandidateKeepsTheOriginalThreadAndDoesNotConsumeRepairBudget() {
        val prior=checkpoint("selected")
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(prior)))
        val api=Api().apply {onCandidates={fail("valid saved candidate must not be replaced")}}
        assertEquals(TaskStatus.SUCCESS,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(listOf("20"),api.writes.map {it["thread_id"]})
        val saved=store.state.checkpoints.single().values
        assertEquals("20",saved["threadId"]);assertEquals("false",saved["candidateRepairUsed"])
        assertEquals("1",saved["likeAttempts"]);assertEquals("0",saved["unlikeAttempts"])
    }
    @Test fun failedCandidateRepairBudgetIsSavedBeforeSearchAndCannotSearchAgainAfterRestart() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))))
        var searches=0
        val api=Api().apply {
            candidateThreads=(20..32).map {it.toString()}
            onRead={body,_ -> body.getJSONObject("forum").put("id",11)}
            onCandidates={searches++;assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])}
        }
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals("20",store.state.checkpoints.single().values["threadId"])
        assertEquals("true",store.state.checkpoints.single().values["candidateRepairUsed"])
        assertEquals(11,api.reads.size)
        assertEquals(noCandidate,task(store,api).query(uid,bduss,target))
        assertEquals(noCandidate,task(store,api).execute(uid,bduss,tbs,target,listOf(forum)))
        assertEquals(3,searches);assertEquals(11,api.reads.size);assertTrue(api.writes.isEmpty())
    }
    @Test fun sentWriteOrOwnerFailureCannotReplaceCandidateOrResetAttempts() {
        for(prior in listOf(checkpoint("like_sent",likes=1),checkpoint("unlike_sent",unlikes=1),checkpoint("selected"))) {
            val ownerFailure=prior.values["stage"]=="selected"
            val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(prior)))
            val api=Api().apply {
                onRead={body,_ -> if(ownerFailure)body.getJSONObject("user").put("id",200) else body.getJSONObject("thread").put("id",99)}
                onCandidates={fail("must not search")}
            }
            expectStatus(if(ownerFailure)TaskStatus.EXPIRED else TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            assertEquals(prior,store.state.checkpoints.single());assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun unwrittenCandidateNetworkOrManualErrorCannotConsumeReplacementOrSearchOtherThreads() {
        for(manual in listOf(false,true)) {
            val prior=checkpoint("selected")
            val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(prior)));val api=Api().apply {
                onRead={body,_ -> if(manual)body.put("error_code",999).put("error_msg","请完成安全验证") else throw IOException("synthetic timeout")}
                onCandidates={fail("must not search")}
            }
            if(manual)expectStatus(TaskStatus.MANUAL){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            else try {task(store,api).execute(uid,bduss,tbs,target,listOf(forum));fail("timeout expected")}catch(_:IOException){}
            assertEquals(prior,store.state.checkpoints.single());assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun wrongOwnerOrForumNeverGetsLiked() {
        for(wrongOwner in listOf(true,false)) {
            val store=MemoryStore(AppState(listOf(account)));val api=Api().apply {if(wrongOwner)responseOwner="200" else responseForum="11"}
            expectStatus(if(wrongOwner)TaskStatus.EXPIRED else TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
            assertTrue(api.writes.isEmpty())
        }
    }
    @Test fun accountAndPeriodCheckpointsStayIsolated() {
        val otherTarget=TiebaLikeTask.target("200","10","测试")
        val otherAccount=account.copy(id="account-clone",userId="200",targets=listOf(otherTarget))
        val store=MemoryStore(AppState(listOf(account,otherAccount),checkpoints=listOf(
            checkpoint("complete",likes=1,accountId=otherAccount.id),checkpoint("complete",likes=1,period="2000-01-01")
        )))
        val api=Api();val task=task(store,api)
        assertNull(task.query(uid,bduss,target))
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,listOf(forum)).status)
        assertEquals(3,store.state.checkpoints.size)
        assertEquals(2,store.state.checkpoints.count {it.accountId==account.id})
    }
    @Test fun malformedCheckpointNeverSelectsAnotherThread() {
        val invalid=checkpoint("like_sent",likes=3)
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(invalid)));val api=Api()
        expectStatus(TaskStatus.UNKNOWN){task(store,api).execute(uid,bduss,tbs,target,listOf(forum))}
        assertTrue(api.writes.isEmpty());assertTrue(api.reads.isEmpty())
    }
    @Test fun eachFollowedForumGetsItsOwnThreadAndIndependentDailyLimit() {
        val otherForum=forum.copy(id="tieba:forum:11",label="另测吧",metadata=forum.metadata+mapOf("forumId" to "11","forumName" to "另测"))
        val otherTarget=TiebaLikeTask.target(uid,"11","另测")
        val store=MemoryStore(AppState(listOf(account.copy(targets=listOf(forum,target,otherForum,otherTarget),enabled=setOf(target.id,otherTarget.id)))))
        val first=Api();val second=Api(candidateThread="21",initialForum="11")
        val task=TiebaLikeTask(store,{path,fields ->
            if(fields["kw"]=="另测" || fields["kz"]=="21" || fields["thread_id"]=="21") second.call(path,fields) else first.call(path,fields)
        },{0})
        val forums=listOf(forum,otherForum)
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,target,forums).status)
        assertNull(task.query(uid,bduss,otherTarget))
        assertEquals(TaskStatus.SUCCESS,task.execute(uid,bduss,tbs,otherTarget,forums).status)
        assertEquals(setOf("tieba:like:10","tieba:like:11"),store.state.checkpoints.map {it.targetId}.toSet())
        assertEquals(setOf("20","21"),store.state.checkpoints.map {it.values["threadId"]}.toSet())
        assertEquals(listOf("20"),first.writes.map {it["thread_id"]})
        assertEquals(listOf("21"),second.writes.map {it["thread_id"]})
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,target,forums).status)
        assertEquals(TaskStatus.ALREADY,task.execute(uid,bduss,tbs,otherTarget,forums).status)
        assertEquals(1,first.writes.size);assertEquals(1,second.writes.size)
    }
    @Test fun anotherForumsCheckpointOrMismatchedTargetCannotBeReused() {
        val wrongCheckpoint=checkpoint("complete",likes=1).let {it.copy(values=it.values+("forumId" to "11"))}
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(wrongCheckpoint)));val api=Api();val task=task(store,api)
        expectStatus(TaskStatus.UNKNOWN){task.query(uid,bduss,target)}
        expectStatus(TaskStatus.UNKNOWN){task.execute(uid,bduss,tbs,target.copy(id="tieba:like:11"),listOf(forum))}
        assertTrue(api.writes.isEmpty());assertTrue(api.reads.isEmpty())
    }
    @Test fun resumedTaskNeverChangesToAnotherForumIfTheSelectedOneWasUnfollowed() {
        val store=MemoryStore(AppState(listOf(account),checkpoints=listOf(checkpoint("selected"))));val api=Api()
        val unrelated=forum.copy(id="tieba:forum:11",metadata=forum.metadata+("forumId" to "11"))
        assertEquals(TaskStatus.UNKNOWN,task(store,api).execute(uid,bduss,tbs,target,listOf(unrelated)).status)
        assertTrue(api.writes.isEmpty());assertEquals("20",store.state.checkpoints.single().values["threadId"])
    }
    @Test fun threadIdentityAndAnonymousPagesCannotProveOwnVote() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        fun body()=JSONObject("""{"error_code":0,"user":{"id":100,"is_login":1},"forum":{"id":10},"thread":{"id":20,"agree":{"has_agree":1}}}""")
        val wrongThread=body().apply {getJSONObject("thread").put("id",21)}
        val wrongForum=body().apply {getJSONObject("forum").put("id",11)}
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(wrongThread,uid,post)}
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(wrongForum,uid,post)}
        expectStatus(TaskStatus.EXPIRED){TiebaLikeCodec.liked(body().apply {getJSONObject("user").put("id",200)},uid,post)}
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body().apply {remove("user")},uid,post)}
        expectStatus(TaskStatus.EXPIRED){TiebaLikeCodec.liked(body().apply {getJSONObject("user").put("is_login",0).put("id",0)},uid,post)}
    }
    @Test fun redundantForumZeroIsUnsetOnlyAfterMatchingMandatoryThreadForumAndOwner() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        fun body()=JSONObject("""{"error_code":0,"user":{"id":100,"is_login":1},"forum":{"id":10},"thread":{"id":20,"agree":{"has_agree":1}}}""")
        for(zero in listOf<Any>(0,0L,"0")) {
            assertTrue(TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",zero)},uid,post))
            expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",zero).put("id",21)},uid,post)}
            expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",zero);getJSONObject("forum").put("id",11)},uid,post)}
            expectStatus(TaskStatus.EXPIRED){TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",zero);getJSONObject("user").put("id",200)},uid,post)}
        }
        for(invalid in listOf<Any>(JSONObject.NULL,-1,"synthetic-secret",true,0.0,"00","-0"))
            expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",invalid)},uid,post)}
        assertTrue(TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",10)},uid,post))
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("fid",11)},uid,post)}
    }
    @Test fun identityDiagnosticsContainOnlyPublicNumericIdsAndDistinguishFieldsAndUnknownShapes() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        fun body()=JSONObject("""{"error_code":0,"user":{"id":100,"is_login":1},"forum":{"id":10},"thread":{"id":20,"agree":{"has_agree":1}}}""")
        for((field,changed) in listOf(
            "thread_id" to body().apply {getJSONObject("thread").put("id",21)},
            "forum_id" to body().apply {getJSONObject("forum").put("id",11)},
            "redundant_fid" to body().apply {getJSONObject("thread").put("fid",11)})) {
            try {TiebaLikeCodec.liked(changed,uid,post);fail("identity mismatch expected")}catch(e:AdapterException) {
                assertEquals("tieba field=$field expected=${if(field=="thread_id")20 else 10} actual=${if(field=="thread_id")21 else 11}",e.diagnostic)
                assertTrue(TiebaLikeCodec.explicitIdentityMismatch(e))
            }
        }
        for((value,description) in listOf<Pair<Any,String>>(JSONObject.NULL to "missing",0 to "zero","synthetic-secret" to "invalid")) {
            try {TiebaLikeCodec.liked(body().apply {getJSONObject("thread").put("id",value)},uid,post);fail("unknown identity expected")}catch(e:AdapterException) {
                assertEquals("tieba field=thread_id expected=20 actual=$description",e.diagnostic)
                assertFalse(TiebaLikeCodec.explicitIdentityMismatch(e));assertFalse(e.message.contains("synthetic-secret"))
            }
        }
    }
    @Test fun responseCodesAndPersonalStateMustBeExplicit() {
        for(raw in listOf("{}","{\"error_code\":null}","{\"error_code\":0.0}","{\"error_code\":false}","{\"error_code\":999,\"error_msg\":\"synthetic-secret\"}"))
            expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.requireSuccess(JSONObject(raw),"点赞")}
        expectStatus(TaskStatus.MANUAL){TiebaLikeCodec.requireSuccess(JSONObject("{\"error_code\":999,\"error_msg\":\"请输入验证码\"}"),"点赞")}
        expectStatus(TaskStatus.EXPIRED){TiebaLikeCodec.requireSuccess(JSONObject("{\"error_code\":999,\"error_msg\":\"请先登录\"}"),"点赞")}
        val post=TiebaLikeCodec.Post("20","10","测试")
        val body=JSONObject("""{"error_code":0,"user":{"id":100,"is_login":1},"forum":{"id":10},"thread":{"id":20,"agree":{"agree_num":5}},"post_list":[{"agree":{"has_agree":1}}]}""")
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body,uid,post)}
        body.getJSONObject("thread").getJSONObject("agree").put("has_agree",true)
        expectStatus(TaskStatus.UNKNOWN){TiebaLikeCodec.liked(body,uid,post)}
        body.getJSONObject("user").put("is_login",0)
        expectStatus(TaskStatus.EXPIRED){TiebaLikeCodec.liked(body,uid,post)}
    }
    @Test fun detailFailureDiagnosticsIncludeOnlyPublicThreadAndFixedReasonCategory() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        for((code,message,reason,status) in listOf(
            listOf(4,"贴子可能已被删除","thread_unavailable",TaskStatus.UNKNOWN),
            listOf("4","贴子可能已被删除","thread_unavailable",TaskStatus.UNKNOWN),
            listOf(350008,"该贴已被删除，请浏览其他贴子","thread_unavailable",TaskStatus.UNKNOWN),
            listOf(4,"请先登录","login",TaskStatus.EXPIRED),
            listOf(4,"请完成安全验证","verification",TaskStatus.MANUAL),
            listOf(4,"synthetic-secret","other",TaskStatus.UNKNOWN),
            listOf(4,"","missing",TaskStatus.UNKNOWN))) {
            try {TiebaLikeCodec.liked(JSONObject().put("error_code",code).put("error_msg",message).put("BDUSS","synthetic-secret"),uid,post);fail("error expected")}
            catch(e:AdapterException) {
                assertEquals(status,e.status)
                assertEquals("tieba endpoint=pb_page reason=$reason thread_id=20 error_code=$code",e.diagnostic)
                assertEquals(reason=="thread_unavailable",TiebaLikeCodec.unavailableCandidate(e))
                assertFalse(e.message.contains("synthetic-secret"));assertFalse(e.diagnostic.contains("synthetic-secret"))
            }
        }
    }
    @Test fun unavailablePairIsDetailOnlyAndMalformedCodesNeverAuthorizeCandidateReplacement() {
        val post=TiebaLikeCodec.Post("20","10","测试")
        for(code in listOf<Any>(4.0,true,JSONObject.NULL,"invalid")) {
            val body=JSONObject().put("error_code",code).put("error_msg","贴子可能已被删除")
            try {TiebaLikeCodec.liked(body,uid,post);fail("error expected")}catch(e:AdapterException) {
                assertEquals(TaskStatus.UNKNOWN,e.status)
                assertFalse(TiebaLikeCodec.unavailableCandidate(e))
            }
        }
        for(action in listOf("读取候选帖子","点赞")) {
            try {TiebaLikeCodec.requireSuccess(JSONObject().put("error_code",4).put("error_msg","贴子可能已被删除"),action);fail("error expected")}
            catch(e:AdapterException) {assertEquals("tieba error_code=4",e.diagnostic);assertFalse(TiebaLikeCodec.unavailableCandidate(e))}
        }
    }
}
