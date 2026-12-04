package com.fundradar.core.direction1d;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** Java权威档案：先提交预测，再新事务回读；所有个人查询必须携带认证用户编号。 */
@Repository
public class Direction1dRepository {
    private final JdbcClient db; private final ObjectMapper json; private final TransactionTemplate tx;
    public Direction1dRepository(JdbcClient db,ObjectMapper json,PlatformTransactionManager manager) {
        this.db=db; this.json=json; tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }
    public String encode(Object value) { try { return json.writeValueAsString(value); } catch(Exception e) { throw new IllegalStateException(e); } }
    public JsonNode decode(String value) { try { return json.readTree(value); } catch(Exception e) { throw new IllegalStateException("档案原文无法读取",e); } }
    public Instant now() { return db.sql("SELECT clock_timestamp()").query((r,n)->r.getTimestamp(1).toInstant()).single(); }
    // 取消订阅限制后仍按有效账号、角色和关注权限取范围；历史订阅表只保留，不再读取或写入。
    private static final String ELIGIBLE_USER = """
          u.status='ACTIVE'
          AND EXISTS(SELECT 1 FROM system_role r WHERE r.role_code=u.role AND r.status='ACTIVE')
          AND (SELECT count(*) FROM role_permission p WHERE p.role_code=u.role
            AND p.permission_code IN ('FUND_READ','WATCHLIST_SELF_READ','WATCHLIST_SELF_WRITE'))=3
          """;

    /** 自动任务分页扫描有关注基金的有效账号，不要求曾经开启个人实验。 */
    public List<UUID> users(UUID after) {
        return db.sql("SELECT u.user_id FROM user_account u WHERE " + ELIGIBLE_USER + """
          AND (:after::uuid IS NULL OR u.user_id>:after)
          AND EXISTS(SELECT 1 FROM watchlist_item w WHERE w.user_id=u.user_id)
          ORDER BY u.user_id LIMIT 50
          """).param("after",after).query(UUID.class).list();
    }

    /** 同步任务仅交换去重基金代码；不向 Python 暴露账号、金额或个人关注归属。 */
    public List<String> predictionFundCodes(String after) {
        return db.sql("SELECT DISTINCT w.fund_code FROM watchlist_item w JOIN user_account u USING(user_id) WHERE "
                + ELIGIBLE_USER + " AND w.fund_code>:after ORDER BY w.fund_code LIMIT 100")
                .param("after",after).query(String.class).list();
    }

    /** 一键同步的关注范围限定为触发账号，同时重新检查账号状态及必要权限。 */
    public List<String> predictionFundCodes(String after,UUID owner) {
        return db.sql("SELECT w.fund_code FROM watchlist_item w JOIN user_account u USING(user_id) WHERE "
                + ELIGIBLE_USER + " AND u.user_id=:owner AND w.fund_code>:after ORDER BY w.fund_code LIMIT 100")
                .param("owner",owner).param("after",after).query(String.class).list();
    }

    /** 定时评分和预测使用页面模拟持仓；只计已确认且仍有份额的基金。 */
    public List<String> heldFundCodes(String after,UUID owner) {
        boolean valid=db.sql("SELECT EXISTS(SELECT 1 FROM user_account u WHERE " + ELIGIBLE_USER
                + " AND u.user_id=:owner AND EXISTS(SELECT 1 FROM role_permission rp WHERE rp.role_code=u.role "
                + "AND rp.permission_code='PORTFOLIO_SELF_READ'))")
                .param("owner",owner).query(Boolean.class).single();
        if(!valid) throw new com.fundradar.core.auth.service.AccessDeniedException();
        return db.sql("SELECT p.fund_code FROM sim_position p JOIN user_account u USING(user_id) WHERE "
                + ELIGIBLE_USER + " AND EXISTS(SELECT 1 FROM role_permission rp WHERE rp.role_code=u.role "
                + "AND rp.permission_code='PORTFOLIO_SELF_READ') AND u.user_id=:owner "
                + "AND (p.snapshot->>'shares')::numeric>0 AND p.fund_code>:after ORDER BY p.fund_code LIMIT 100")
                .param("owner",owner).param("after",after).query(String.class).list();
    }

    public boolean holds(UUID user,String code) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM sim_position WHERE user_id=:u AND fund_code=:c "
                + "AND (snapshot->>'shares')::numeric>0)")
                .param("u",user).param("c",code).query(Boolean.class).single();
    }

    public boolean predictionEligible(UUID owner,String code) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM user_account u WHERE "
                + ELIGIBLE_USER + " AND u.user_id=:owner AND (EXISTS(SELECT 1 FROM watchlist_item w "
                + "WHERE w.user_id=u.user_id AND w.fund_code=:code) OR EXISTS(SELECT 1 FROM sim_position p "
                + "WHERE p.user_id=u.user_id AND p.fund_code=:code AND (p.snapshot->>'shares')::numeric>0)))")
                .param("owner",owner).param("code",code).query(Boolean.class).single();
    }

    /** 每只基金生成一次公共预测，再分页关联到实际关注它的有效账号。 */
    public List<UUID> predictionUsers(String code,UUID after) {
        return db.sql("SELECT u.user_id FROM user_account u JOIN watchlist_item w USING(user_id) WHERE "
                + ELIGIBLE_USER + " AND w.fund_code=:code AND (:after::uuid IS NULL OR u.user_id>:after) ORDER BY u.user_id LIMIT 50")
                .param("code",code).param("after",after).query(UUID.class).list();
    }
    public List<Map<String,Object>> watchPage(UUID user,String after,int size) {
        return db.sql("""
          SELECT fund_code,fund_type FROM watchlist_item WHERE user_id=:u AND fund_code>:after ORDER BY fund_code LIMIT :size
          """).param("u",user).param("after",after==null?"":after).param("size",Math.min(100,size)).query().listOfRows();
    }
    public boolean follows(UUID user,String code) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM watchlist_item WHERE user_id=:u AND fund_code=:c) "
                + "OR EXISTS(SELECT 1 FROM sim_position WHERE user_id=:u AND fund_code=:c AND (snapshot->>'shares')::numeric>0)")
                .param("u",user).param("c",code).query(Boolean.class).single();
    }
    /** 原作业编号只从本人已关联的档案取得；浏览器不能指定其他账号或公共作业编号。 */
    public Map<String,Object> evidenceSource(UUID user,String code,UUID forecastId) {
        return db.sql("""
          SELECT f.source_job_id,f.content_hash FROM direction_1d_forecast f
          JOIN direction_1d_user_forecast u USING(forecast_id)
          WHERE u.user_id=:user AND f.fund_code=:code AND f.forecast_id=:id
          """).param("user",user).param("code",code).param("id",forecastId)
                .query().listOfRows().stream().findFirst().orElseThrow(()->new NoSuchElementException("预测记录不属于本人"));
    }
    public UUID scope(UUID user,LocalDate target,List<Map<String,Object>> items) {
        UUID id=UUID.randomUUID(); String raw=encode(items);
        db.sql("""
          INSERT INTO direction_1d_scope_snapshot(snapshot_id,user_id,target_nav_date,items,scope_hash)
          VALUES(:id,:u,:target,CAST(:items AS jsonb),:hash)
          """).param("id",id).param("u",user).param("target",target).param("items",raw).param("hash",Direction1dPolicy.hash(raw)).update();
        return id;
    }
    public void attempt(UUID scope,String code,LocalDate target,UUID job,String status,Object reasons) {
        db.sql("""
          INSERT INTO direction_1d_attempt(attempt_id,scope_snapshot_id,fund_code,target_nav_date,source_job_id,status,reasons,next_retry_at,trace_id)
          VALUES(:id,:scope,:code,:target,:job,:status,CAST(:reasons AS jsonb),clock_timestamp()+interval '30 minutes',:trace)
          """).param("id",UUID.randomUUID()).param("scope",scope).param("code",code).param("target",target).param("job",job)
                .param("status",status).param("reasons",encode(reasons)).param("trace",com.fundradar.core.common.trace.TraceContext.getTraceId()).update();
    }
    public UUID currentPublic(String code,LocalDate target) {
        return currentPublic(code,target,Direction1dPolicy.ACTIVE_PROTOCOL);
    }
    /** 续接最近一次公共计算，防止异步任务完成后因下一轮换请求编号而丢失保存机会。 */
    public UUID pendingJob(String code,LocalDate target) {
        return db.sql("""
          SELECT source_job_id FROM (
            SELECT source_job_id,status FROM direction_1d_attempt
            WHERE fund_code=:code AND target_nav_date=:target AND source_job_id IS NOT NULL
            ORDER BY attempted_at DESC,attempt_id DESC LIMIT 1
          ) latest WHERE status IN ('QUEUED','RUNNING')
          """).param("code",code).param("target",target).query(UUID.class).optional().orElse(null);
    }
    /** 只续接原作业已登记的账号范围，按快照分页；新增关注者不能借状态查询扩大处理范围。 */
    public List<Map<String,Object>> syncJobScopes(String code,LocalDate target,UUID job,UUID after) {
        return syncJobScopes(code,target,job,after,null);
    }

    /** 个人批次恢复仍保留原账号边界；不能关联同一公共作业下的其他账号。 */
    public List<Map<String,Object>> syncJobScopes(String code,LocalDate target,UUID job,UUID after,UUID owner) {
        return db.sql("""
          SELECT DISTINCT s.snapshot_id,s.user_id FROM direction_1d_attempt a
          JOIN direction_1d_scope_snapshot s ON s.snapshot_id=a.scope_snapshot_id
          JOIN user_account u ON u.user_id=s.user_id
          JOIN watchlist_item w ON w.user_id=u.user_id AND w.fund_code=a.fund_code
          WHERE a.fund_code=:code AND a.target_nav_date=:target AND s.target_nav_date=:target
            AND a.source_job_id=:job AND (:after::uuid IS NULL OR s.snapshot_id>:after)
            AND (:owner::uuid IS NULL OR s.user_id=:owner) AND
          """+ELIGIBLE_USER+" ORDER BY s.snapshot_id LIMIT 50")
                .param("code",code).param("target",target).param("job",job).param("after",after)
                .param("owner",owner).query().listOfRows();
    }
    /** 追加原任务核对回执；尝试表是不可变证据，不能UPDATE原始排队记录。 */
    @Transactional
    public void finishSyncJob(String code,LocalDate target,UUID job,String state,String reason) {
        finishSyncJob(code,target,job,state,reason,null);
    }

    @Transactional
    public void finishSyncJob(String code,LocalDate target,UUID job,String state,String reason,UUID owner) {
        // 同一公共作业的个人/市场核对共用事务锁，避免并发查询重复追加终态证据。
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,0))")
                .param("key","direction1d-finish:"+job).query().singleRow();
        db.sql("""
          INSERT INTO direction_1d_attempt(attempt_id,scope_snapshot_id,fund_code,target_nav_date,source_job_id,
            attempted_at,status,reasons,next_retry_at,trace_id)
          SELECT gen_random_uuid(),scope_snapshot_id,fund_code,target_nav_date,source_job_id,
            clock_timestamp(),:state,CAST(:reasons AS jsonb),NULL,trace_id
          FROM (
            SELECT DISTINCT ON(scope_snapshot_id) a.* FROM direction_1d_attempt a
            WHERE fund_code=:code AND target_nav_date=:target AND source_job_id=:job
              AND (:owner::uuid IS NULL OR scope_snapshot_id IN
                (SELECT snapshot_id FROM direction_1d_scope_snapshot WHERE user_id=:owner))
            ORDER BY scope_snapshot_id,attempted_at DESC,attempt_id DESC
          ) latest WHERE status IN ('QUEUED','RUNNING')
          """).param("code",code).param("target",target).param("job",job).param("state",state)
                .param("reasons",encode(reason==null?List.of():List.of(reason))).param("owner",owner).update();
    }
    private UUID currentPublic(String code,LocalDate target,String protocol) {
        return db.sql("SELECT forecast_id FROM direction_1d_current WHERE fund_code=:code AND target_nav_date=:target AND protocol=:protocol")
                .param("code",code).param("target",target).param("protocol",protocol).query(UUID.class).optional().orElse(null);
    }
    /** 最新日期同日并存两版时优先三分类；历史游标排序不改变，旧记录仍完整保留。 */
    public Map<String,Object> currentHistory(UUID user,String code) {
        return currentHistory(user,code,Direction1dPolicy.ACTIVE_PROTOCOL);
    }
    public Map<String,Object> currentHistory(UUID user,String code,String protocol) {
        UUID id=db.sql("""
          SELECT f.forecast_id FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id)
          JOIN direction_1d_forecast_receipt r USING(forecast_id)
          LEFT JOIN direction_1d_current c ON c.protocol=f.protocol AND c.fund_code=f.fund_code
            AND c.target_nav_date=f.target_nav_date
          WHERE u.user_id=:user AND f.fund_code=:code AND r.status='VERIFIED'
            AND f.protocol=:protocol
          ORDER BY f.target_nav_date DESC,(f.protocol=:protocol) DESC,
            (c.forecast_id=f.forecast_id) DESC NULLS LAST,f.revision_sequence DESC,f.stored_at DESC,f.forecast_id DESC LIMIT 1
          """).param("user",user).param("code",code).param("protocol",protocol)
                .query(UUID.class).optional().orElse(null);
        return Map.of("items",id==null?List.of():List.of(detail(user,id)),"page",1,"pageSize",1,"totalCount",id==null?0:1);
    }
    /** 是否新建由持有数据库去重锁的事务决定，避免自动任务和手动任务并发时重复计为新生成。 */
    public record ArchivedForecast(UUID forecastId,boolean created) {}
    public ArchivedForecast archive(UUID job,String raw,String hash,String expectedCode) {
        JsonNode p=Direction1dPolicy.validate(json,raw,hash,expectedCode,now());
        ArchivedForecast saved=tx.execute(ignored->{
            String scopeKey=p.path("protocol").asText()+":"+expectedCode+":"+p.path("target_nav_date").asText();
            db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,721109))").param("key",scopeKey).query((r,n)->0).list();
            UUID existing=db.sql("""
              SELECT forecast_id FROM direction_1d_forecast WHERE fund_code=:code
                AND target_nav_date=:target AND protocol=:protocol AND content_hash=:hash
              ORDER BY stored_at LIMIT 1
              """).param("code",expectedCode).param("target",LocalDate.parse(p.path("target_nav_date").asText()))
                .param("protocol",p.path("protocol").asText()).param("hash",hash).query(UUID.class).optional().orElse(null);
            if(existing!=null) return new ArchivedForecast(existing,false);
            if(!now().isBefore(Direction1dPolicy.instant(p,"deadline_at")))
                throw new IllegalArgumentException("MISSED_DEADLINE");
            UUID id=UUID.randomUUID();
            db.sql("""
              INSERT INTO direction_1d_forecast(forecast_id,source_job_id,protocol,cohort_id,fund_code,base_nav_date,target_nav_date,
                calendar_version,window_open_at,deadline_at,payload_json,payload,input_hash,content_hash,generated_at,
                revision_sequence,input_identity)
              VALUES(:id,:job,:protocol,:cohort,:code,:base,:target,:calendar,:open,:deadline,:raw,CAST(:raw AS jsonb),
                :input,:hash,:generated,:sequence,:identity)
              """).param("id",id).param("job",job).param("protocol",p.path("protocol").asText()).param("cohort",p.path("cohort_id").asText())
                    .param("code",expectedCode).param("base",LocalDate.parse(p.path("base_nav_date").asText()))
                    .param("target",LocalDate.parse(p.path("target_nav_date").asText())).param("calendar",p.path("calendar_version").asText())
                    .param("open",Timestamp.from(Direction1dPolicy.instant(p,"window_open_at")))
                    .param("deadline",Timestamp.from(Direction1dPolicy.instant(p,"deadline_at"))).param("raw",raw)
                    .param("input",p.path("input_hash").asText()).param("hash",hash)
                    .param("generated",Timestamp.from(Direction1dPolicy.instant(p,"generated_at")))
                    .param("sequence",p.path("revision_sequence").asLong(0))
                    .param("identity",p.path("input_identity").asText(null)).update();
            if(Direction1dAnalysisPolicy.PROTOCOL.equals(p.path("protocol").asText())) {
                // 单一综合方向只作统计投影，没有训练模型和概率。
                db.sql("""
                  INSERT INTO direction_1d_forecast_score(forecast_id,branch_id,predicted_direction,status)
                  VALUES(:id,'PRIMARY',:direction,'AVAILABLE')
                  """).param("id",id).param("direction",p.path("analysis").path("direction").asText()).update();
            } else for(JsonNode b:p.path("branches")) saveScore(id,b,false);
            for(JsonNode b:p.path("baselines")) saveScore(id,b,true);
            return new ArchivedForecast(id,true);
        });
        confirm(saved.forecastId());
        promote(saved.forecastId());
        UUID current=currentPublic(expectedCode,LocalDate.parse(p.path("target_nav_date").asText()),p.path("protocol").asText());
        if(current==null) throw new IllegalArgumentException("MISSED_DEADLINE");
        return current.equals(saved.forecastId())?saved:new ArchivedForecast(current,false);
    }

    /** 已提交原文和回执均成功后才切换引用；数据库触发器再次检查截止和单调顺序。 */
    public void promote(UUID id) {
        tx.executeWithoutResult(ignored->db.sql("""
          INSERT INTO direction_1d_current(protocol,fund_code,target_nav_date,forecast_id,revision_sequence)
          SELECT f.protocol,f.fund_code,f.target_nav_date,f.forecast_id,f.revision_sequence
          FROM direction_1d_forecast f JOIN direction_1d_forecast_receipt r USING(forecast_id)
          WHERE f.forecast_id=:id AND r.status='VERIFIED' AND clock_timestamp()<f.deadline_at
            AND r.content_hash=f.content_hash
          ON CONFLICT(protocol,fund_code,target_nav_date) DO UPDATE
            SET forecast_id=EXCLUDED.forecast_id,revision_sequence=EXCLUDED.revision_sequence,selected_at=clock_timestamp()
            WHERE EXCLUDED.revision_sequence>direction_1d_current.revision_sequence
          """).param("id",id).update());
    }
    private void saveScore(UUID id,JsonNode b,boolean baseline) {
        db.sql("""
          INSERT INTO direction_1d_forecast_score(forecast_id,branch_id,model_id,model_hash,score,predicted_direction,status,train_as_of)
          VALUES(:id,:branch,:model,:hash,:score,:direction,:status,:train)
          """).param("id",id).param("branch",b.path("branch_id").asText())
                .param("model",baseline||b.path("model_id").isNull()?null:UUID.fromString(b.path("model_id").asText()))
                .param("hash",baseline?null:b.path("model_hash").asText(null))
                .param("score",baseline||b.path("score").isNull()?null:b.path("score").asDouble())
                .param("direction",b.path("predicted_direction").asText(null))
                .param("status",baseline?(b.path("predicted_direction").isNull()?"UNAVAILABLE":"AVAILABLE"):b.path("status").asText())
                .param("train",b.has("train_as_of")?Timestamp.from(Direction1dPolicy.instant(b,"train_as_of")):null).update();
    }
    /** 此方法在archive事务完成后执行，确认时读取的原始预测已真实提交。 */
    public void confirm(UUID id) {
        tx.executeWithoutResult(ignored->{
            var row=db.sql("SELECT payload_json,content_hash,generated_at,stored_at,deadline_at FROM direction_1d_forecast WHERE forecast_id=:id")
                    .param("id",id).query((r,n)->Map.of("raw",r.getString(1),"hash",r.getString(2),"generated",r.getTimestamp(3).toInstant(),
                            "stored",r.getTimestamp(4).toInstant(),"deadline",r.getTimestamp(5).toInstant())).single();
            Instant verified=now();
            String status=Direction1dPolicy.hash((String)row.get("raw")).equals(row.get("hash"))
                    ?Direction1dPolicy.receipt((Instant)row.get("generated"),(Instant)row.get("stored"),verified,(Instant)row.get("deadline")):"HASH_MISMATCH";
            db.sql("""
              INSERT INTO direction_1d_forecast_receipt(forecast_id,receipt_verified_at,content_hash,status)
              VALUES(:id,:at,:hash,:status) ON CONFLICT DO NOTHING
              """).param("id",id).param("at",Timestamp.from(verified)).param("hash",row.get("hash")).param("status",status).update();
        });
    }
    public void link(UUID user,UUID forecast,UUID scope) {
        // 用户新增关注只在真实截止前关联；取消关注后不会产生新关系。
        db.sql("""
          INSERT INTO direction_1d_user_forecast(user_id,forecast_id,scope_snapshot_id)
          SELECT :u,f.forecast_id,:scope FROM direction_1d_forecast f
          WHERE f.forecast_id=:id AND clock_timestamp()<f.deadline_at
            AND (EXISTS(SELECT 1 FROM watchlist_item w WHERE w.user_id=:u AND w.fund_code=f.fund_code)
              OR EXISTS(SELECT 1 FROM sim_position p WHERE p.user_id=:u AND p.fund_code=f.fund_code
                AND (p.snapshot->>'shares')::numeric>0))
            AND EXISTS(SELECT 1 FROM user_account u WHERE u.user_id=:u AND u.status='ACTIVE')
          ON CONFLICT DO NOTHING
          """).param("u",user).param("id",forecast).param("scope",scope).update();
    }
    public List<Map<String,Object>> reviewPage(UUID after) {
        return db.sql("""
          SELECT f.forecast_id,f.source_job_id,f.fund_code,f.base_nav_date,f.target_nav_date,c.market_revision,
            EXISTS(SELECT 1 FROM direction_1d_verified_outcome o WHERE o.forecast_id=f.forecast_id) AS has_outcome
          FROM direction_1d_forecast f LEFT JOIN direction_1d_review_checkpoint c USING(forecast_id)
          WHERE f.target_nav_date<=(clock_timestamp() AT TIME ZONE 'Asia/Shanghai')::date
            AND (f.payload->>'expires_at')::timestamptz>clock_timestamp()
            AND (:after::uuid IS NULL OR f.forecast_id>:after) ORDER BY f.forecast_id LIMIT 50
          """).param("after",after).query().listOfRows();
    }
    /** 结果持久化、需要的学习回执均成功后才调用；失败保留原水位，下轮可重试。 */
    public void reviewed(UUID forecast,String revision) {
        db.sql("""
          INSERT INTO direction_1d_review_checkpoint(forecast_id,market_revision) VALUES(:id,:revision)
          ON CONFLICT(forecast_id) DO UPDATE SET market_revision=EXCLUDED.market_revision,checked_at=clock_timestamp()
          """).param("id",forecast).param("revision",revision).update();
    }
    /** 每日任务仅核对本人当前模拟正份额持仓的原档案，截止日固定且逐页有界。 */
    public List<Map<String,Object>> dueOutcomes(UUID owner,LocalDate dueBefore,UUID after) {
        return dueOutcomes(owner,dueBefore,after,false);
    }
    public List<String> archivedFundCodes(UUID owner) {
        heldFundCodes("",owner);
        return db.sql("SELECT DISTINCT f.fund_code FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id) "
                +"WHERE u.user_id=:owner ORDER BY f.fund_code").param("owner",owner).query(String.class).list();
    }
    public List<Map<String,Object>> dueOutcomes(UUID owner,LocalDate dueBefore,UUID after,boolean archive) {
        heldFundCodes("",owner); // 即使空持仓也验证账号和权限，不能退回公共范围。
        return db.sql("""
          SELECT f.forecast_id,f.source_job_id,f.fund_code,
            EXISTS(SELECT 1 FROM direction_1d_verified_outcome o WHERE o.forecast_id=f.forecast_id) AS has_outcome
          FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id)
          WHERE u.user_id=:owner AND f.target_nav_date<:dueBefore
            AND (f.payload->>'expires_at')::timestamptz>clock_timestamp()
            AND (:after::uuid IS NULL OR f.forecast_id>:after)
            AND (:archive OR EXISTS(SELECT 1 FROM sim_position p WHERE p.user_id=:owner AND p.fund_code=f.fund_code
              AND (p.snapshot->>'shares')::numeric>0))
          ORDER BY f.forecast_id LIMIT 50
          """).param("owner",owner).param("dueBefore",dueBefore).param("after",after).param("archive",archive).query().listOfRows();
    }
    public void outcomeCheck(UUID forecast,String status) {
        db.sql("""
          INSERT INTO direction_1d_outcome_check(forecast_id,status) VALUES(:id,:status)
          ON CONFLICT(forecast_id) DO UPDATE SET status=EXCLUDED.status,checked_at=clock_timestamp()
          """).param("id",forecast).param("status",status).update();
    }
    public boolean hasVerifiedOutcome(UUID id) {
        return db.sql("SELECT EXISTS(SELECT 1 FROM direction_1d_verified_outcome WHERE forecast_id=:id)")
                .param("id",id).query(Boolean.class).single();
    }
    public Map<String,Object> outcomeSummary(UUID owner,LocalDate dueBefore) {
        return outcomeSummary(owner,dueBefore,false);
    }
    public Map<String,Object> outcomeSummary(UUID owner,LocalDate dueBefore,boolean archive) {
        heldFundCodes("",owner);
        return db.sql("""
          WITH due AS (
            SELECT f.forecast_id,c.status,
              EXISTS(SELECT 1 FROM direction_1d_verified_outcome o WHERE o.forecast_id=f.forecast_id) AS ready
            FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id)
            LEFT JOIN direction_1d_outcome_check c USING(forecast_id)
            WHERE u.user_id=:owner AND f.target_nav_date<:dueBefore
              AND (f.payload->>'expires_at')::timestamptz>clock_timestamp()
              AND (:archive OR EXISTS(SELECT 1 FROM sim_position p WHERE p.user_id=:owner AND p.fund_code=f.fund_code
                AND (p.snapshot->>'shares')::numeric>0))
          ) SELECT count(*) AS total,count(*) FILTER(WHERE ready) AS completed,
            count(*) FILTER(WHERE NOT ready AND status='PENDING_DATA') AS pending,
            count(*) FILTER(WHERE NOT ready AND status='FAILED') AS failed,
            count(*) FILTER(WHERE NOT ready AND (status IS NULL OR status='SUCCEEDED')) AS remaining
          FROM due
          """).param("owner",owner).param("dueBefore",dueBefore).param("archive",archive).query().singleRow();
    }
    public void outcome(UUID id,JsonNode label) {
        JsonNode p=label.path("payload");
        if(!"AVAILABLE".equals(p.path("status").asText())) return;
        tx.executeWithoutResult(ignored->{
            db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key,721110))").param("key",id.toString()).query((r,n)->0).list();
            JsonNode original=decode(db.sql("SELECT payload_json FROM direction_1d_forecast WHERE forecast_id=:id").param("id",id).query(String.class).single());
            Direction1dPolicy.validateLabel(json,label,original,now());
            var a=new java.math.BigDecimal(p.path("base_unit_nav").asText()); var b=new java.math.BigDecimal(p.path("target_unit_nav").asText());
            if(a.signum()<=0||b.signum()<=0 || p.path("y").asInt(-1)!=(b.compareTo(a)>0?1:0)) throw new IllegalArgumentException("INVALID_LABEL");
            db.sql("""
              INSERT INTO direction_1d_outcome(forecast_id,revision_no,label_snapshot_id,label_hash,payload,base_unit_nav,target_unit_nav,
                y,actual_direction,nav_return,label_observed_at,revision_reason)
              SELECT :id,COALESCE(MAX(revision_no),0)+1,:snapshot,:hash,CAST(:payload AS jsonb),:a,:b,:y,:direction,:return,:observed,
                CASE WHEN MAX(revision_no) IS NULL THEN 'FIRST_OBSERVED' ELSE 'SOURCE_REVISION' END
              FROM direction_1d_outcome WHERE forecast_id=:id ON CONFLICT(forecast_id,label_hash) DO NOTHING
              """).param("id",id).param("snapshot",UUID.fromString(label.path("snapshot_id").asText()))
                    .param("hash",label.path("content_hash").asText()).param("payload",encode(p)).param("a",a).param("b",b)
                    .param("y",p.path("y").asInt()).param("direction",p.path("actual_direction").asText())
                    .param("return",new java.math.BigDecimal(p.path("nav_return").asText()))
                    .param("observed",Timestamp.from(Direction1dPolicy.instant(p,"label_observed_at"))).update();
        });
    }
    public Map<String,Object> detail(UUID user,UUID id) {
        var row=db.sql("""
          SELECT f.forecast_id,f.payload_json,f.content_hash,f.stored_at,r.receipt_verified_at,r.status,u.linked_at,
            COALESCE((SELECT jsonb_agg(o.payload ORDER BY o.revision_no) FROM direction_1d_verified_outcome o
              WHERE o.forecast_id=f.forecast_id),'[]'::jsonb)::text AS outcomes_json,
            (SELECT status FROM direction_1d_outcome_check WHERE forecast_id=f.forecast_id) AS check_status
          FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id)
          LEFT JOIN direction_1d_forecast_receipt r USING(forecast_id) WHERE f.forecast_id=:id AND u.user_id=:u
          """).param("id",id).param("u",user).query().listOfRows().stream().findFirst().orElseThrow(()->new NoSuchElementException("记录不属于本人"));
        return render(row);
    }
    private Map<String,Object> render(Map<String,Object> row) {
        UUID id=(UUID)row.get("forecast_id"); String raw=(String)row.get("payload_json");
        if(!Direction1dPolicy.hash(raw).equals(row.get("content_hash"))) return Map.of("forecastId",id,"status","EVIDENCE_CORRUPTED");
        JsonNode payload=decode(raw);
        if(payload.has("expires_at") && !Direction1dPolicy.instant(payload,"expires_at").isAfter(now()))
            return Map.of("forecastId",id,"status","EVIDENCE_EXPIRED");
        Map<String,Object> result=new LinkedHashMap<>(); result.put("forecastId",id); result.put("forecast",Direction1dPolicy.view(payload));
        result.put("storedAt",row.get("stored_at")); result.put("receiptVerifiedAt",row.get("receipt_verified_at"));
        result.put("receiptStatus",row.get("status")); result.put("linkedAt",row.get("linked_at"));
        result.put("outcomes",Direction1dPolicy.view(decode((String)row.get("outcomes_json"))));
        result.put("outcomeCheck",Map.of("status",Objects.toString(row.get("check_status"),"UNCHECKED")));
        return result;
    }
    public Map<String,Object> history(UUID user,String code,LocalDate start,LocalDate end,int page,int size) {
        return history(user,code,start,end,page,size,null,null,"","");
    }
    /** 日期+编号游标固定翻页边界，期间新增记录不会挤动后续页；旧page参数继续兼容详情。 */
    public Map<String,Object> history(UUID user,String code,LocalDate start,LocalDate end,int page,int size,
            LocalDate beforeDate,UUID beforeId,String branch,String assessment) {
        String condition=" FROM direction_1d_user_forecast u JOIN direction_1d_forecast f USING(forecast_id) WHERE u.user_id=:u AND (:code='' OR f.fund_code=:code) AND f.target_nav_date BETWEEN :start AND :end";
        condition+=" AND (:branch='' OR EXISTS(SELECT 1 FROM direction_1d_forecast_score b WHERE b.forecast_id=f.forecast_id AND b.branch_id=:branch AND b.status='AVAILABLE'))"
                +" AND (:assessment='' OR (:assessment='ASSESSED')=EXISTS(SELECT 1 FROM direction_1d_verified_outcome o WHERE o.forecast_id=f.forecast_id))";
        String select="SELECT f.forecast_id,f.payload_json,f.content_hash,f.stored_at,u.linked_at,"
                +"(SELECT status FROM direction_1d_outcome_check WHERE forecast_id=f.forecast_id) AS check_status,"
                +"(SELECT receipt_verified_at FROM direction_1d_forecast_receipt WHERE forecast_id=f.forecast_id) AS receipt_verified_at,"
                +"(SELECT status FROM direction_1d_forecast_receipt WHERE forecast_id=f.forecast_id) AS status,"
                +"COALESCE((SELECT jsonb_agg(o.payload ORDER BY o.revision_no) FROM direction_1d_verified_outcome o WHERE o.forecast_id=f.forecast_id),'[]'::jsonb)::text AS outcomes_json";
        var q=db.sql(select+",f.target_nav_date"+condition+" AND (:beforeDate::date IS NULL OR (f.target_nav_date,f.forecast_id)<(:beforeDate,:beforeId)) ORDER BY f.target_nav_date DESC,f.forecast_id DESC LIMIT :size OFFSET :offset")
                .param("u",user).param("code",code==null?"":code).param("start",start).param("end",end).param("size",size)
                .param("branch",branch).param("assessment",assessment).param("beforeDate",beforeDate).param("beforeId",beforeId)
                .param("offset",beforeDate==null?(long)(page-1)*size:0L);
        var rows=q.query().listOfRows();
        long count=db.sql("SELECT count(*)"+condition).param("u",user).param("code",code==null?"":code).param("start",start).param("end",end)
                .param("branch",branch).param("assessment",assessment).query(Long.class).single();
        var out=new LinkedHashMap<String,Object>();out.put("items",rows.stream().map(this::render).toList());out.put("totalCount",count);out.put("page",page);out.put("pageSize",size);
        if (!rows.isEmpty()) {
            var last = rows.get(rows.size() - 1);
            // JDBC 日期按日历日期返回，避免 JSON 序列化把它转成带时区的时刻。
            out.put("nextCursor", Map.of("beforeDate", last.get("target_nav_date").toString(),
                    "beforeId", last.get("forecast_id")));
        }
        return out;
    }
    public List<Map<String,Object>> metrics(UUID user) {
        // 兼容旧调用，同一基金每日只统计最后一次有效输入，更新次数不扩大样本数。
        return db.sql("""
          WITH ranked AS (
            SELECT f.forecast_id,row_number() OVER(PARTITION BY f.protocol,f.fund_code,f.target_nav_date
              ORDER BY f.revision_sequence DESC,f.stored_at DESC,f.forecast_id DESC) AS choice
            FROM direction_1d_forecast f JOIN direction_1d_user_forecast u USING(forecast_id)
            JOIN direction_1d_forecast_receipt r USING(forecast_id)
            WHERE u.user_id=:u AND r.status='VERIFIED' AND r.content_hash=f.content_hash
              AND encode(sha256(convert_to(f.payload_json,'UTF8')),'hex')=f.content_hash
              AND f.generated_at<f.deadline_at AND f.stored_at<f.deadline_at AND r.receipt_verified_at<f.deadline_at)
          SELECT f.protocol,s.branch_id,count(*) FILTER(WHERE r.status='VERIFIED' AND o.y IS NOT NULL) AS assessed_count,
            count(*) FILTER(WHERE r.status='VERIFIED' AND o.y IS NOT NULL AND
              CASE WHEN f.protocol IN ('DIRECTION_1D_V2','DIRECTION_1D_ANALYSIS_V1') THEN s.predicted_direction=o.actual_direction
              ELSE (s.predicted_direction='UP')=(o.y=1) END) AS correct_count,
            count(DISTINCT f.target_nav_date) FILTER(WHERE r.status='VERIFIED' AND o.y IS NOT NULL) AS distinct_target_dates,
            count(*) FILTER(WHERE o.y IS NULL) AS pending_count,
            count(*) FILTER(WHERE o.actual_direction='FLAT') AS flat_count,
            count(*) FILTER(WHERE r.status<>'VERIFIED' OR r.status IS NULL) AS late_or_unverified_count
          FROM direction_1d_user_forecast u JOIN direction_1d_forecast f USING(forecast_id)
          JOIN ranked picked USING(forecast_id)
          JOIN direction_1d_forecast_score s USING(forecast_id) LEFT JOIN direction_1d_forecast_receipt r USING(forecast_id)
          LEFT JOIN direction_1d_verified_outcome o ON o.forecast_id=f.forecast_id AND o.verified_revision_no=1
          WHERE u.user_id=:u AND picked.choice=1 AND s.status='AVAILABLE' GROUP BY f.protocol,s.branch_id ORDER BY f.protocol,s.branch_id
          """).param("u",user).query().listOfRows();
    }
    public void health(String state,int checked,int failed,String message,boolean finish) {
        db.sql("""
          INSERT INTO direction_1d_task_health(task_name,state,started_at,finished_at,checked_count,failed_count,message,next_run_at)
          VALUES('direction-1d',:state,clock_timestamp(),CASE WHEN :finish THEN clock_timestamp() END,:checked,:failed,:message,clock_timestamp()+interval '30 minutes')
          ON CONFLICT(task_name) DO UPDATE SET state=:state,checked_count=:checked,failed_count=:failed,message=:message,
            started_at=CASE WHEN NOT :finish THEN clock_timestamp() ELSE direction_1d_task_health.started_at END,
            finished_at=CASE WHEN :finish THEN clock_timestamp() ELSE direction_1d_task_health.finished_at END,
            next_run_at=clock_timestamp()+interval '30 minutes'
          """).param("state",state).param("checked",checked).param("failed",failed).param("message",message).param("finish",finish).update();
    }
    public List<Map<String,Object>> health() { return db.sql("SELECT * FROM direction_1d_task_health").query().listOfRows(); }
}
