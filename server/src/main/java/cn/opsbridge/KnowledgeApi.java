package cn.opsbridge;

import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1/assistant")
class KnowledgeApi {
    record Entry(String id,String title,String keys,String excerpt){}
    static final List<Entry> manuals=List.of(
        new Entry("OB-M01 §2","循环泵巡视","水泵 循环泵 渗漏 漏水 密封 异响 轴承",
            "记录泵号、异常位置、声音及出现时间，核对上次密封检查和交接记录。由负责人安排现场核实。"),
        new Entry("OB-M02 §3","水温监测","恒温 水温 温度 超温 温差",
            "对照同区域独立读数与测点最近采样时间，标记温度波动区间。将读数与告警编号一并交给值班主管。"),
        new Entry("OB-M03 §1","液位与断报","水位 液位 断报 跳变 传感器",
            "核实测点、单位、网关最后在线时间，区分读数异常与采集缺失，保留异常前后趋势。"),
        new Entry("OB-M04 §4","过滤设备","过滤 滤芯 压差 砂缸",
            "比对进出口表计的同一时段记录，核对最近一次保养记录，登记异常持续时间。"),
        new Entry("OB-M05 §2","增氧设备","增氧 风机 振动 震动",
            "记录风机编号、振动发生时段和同组设备状态，关联历史维修与巡检记录。"));
    final Db db;
    final MonitorMetrics metrics;
    final ObjectMapper json;
    final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    @Value("${ops.ai.enabled:false}") boolean enabled;
    @Value("${ops.ai.endpoint:http://127.0.0.1:11434}") String url;
    KnowledgeApi(Db db,MonitorMetrics metrics,ObjectMapper json){this.db=db;this.metrics=metrics;this.json=json;}

    // The model can select an evidence index only. It never controls SQL, actions or published text.
    Integer rank(String query,List<Entry> refs){
        if(!enabled||refs.isEmpty()||!Set.of("http://127.0.0.1:11434","http://ollama:11434").contains(url))return null;
        try{
            var prompt=new StringBuilder("只输出一个序号，选择最相关的一条参考资料。问题："+query);
            for(int i=0;i<refs.size();i++)prompt.append("\n").append(i+1).append(". ").append(refs.get(i).title());
            var payload=Map.of("model","qwen2.5:0.5b","stream",false,"format",Map.of("type","integer","enum",java.util.stream.IntStream.rangeClosed(1,refs.size()).boxed().toList()),"options",Map.of("temperature",0,"num_predict",6),"prompt",prompt);
            var request=HttpRequest.newBuilder(URI.create(url+"/api/generate")).timeout(Duration.ofSeconds(12))
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload))).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200)return null;
            int i=Integer.parseInt(json.readTree(response.body()).path("response").asString().trim())-1;
            return i>=0&&i<refs.size()?i:null;
        }catch(InterruptedException e){Thread.currentThread().interrupt();return null;}
        catch(Exception unavailable){return null;}
    }
    static String scrub(String text){
        return text.replaceAll("[A-Za-z0-9_.+-]+@[A-Za-z0-9.-]+|[0-9]{7,}","〔已隐藏〕")
            .replaceAll("(?i)(密码|口令|电话|姓名|联系人|token)\\s*[：:=]?\\s*[^，。；\\s]+","〔已隐藏〕");
    }
    Map<String,Object> identity(String actor){
        return db.one("select role_code,auth_version,site_code,area_scope from staff where username=? and enabled=true",actor);
    }
    @PostMapping({"","/search","/drafts","/metrics"})
    Map<String,Object> ask(Authentication auth,@RequestBody Map<String,Object> body){
        String actor=auth.getName(),task=text(body,"task"),raw=text(body,"query");
        String q=raw.matches("(?:WO-[0-9]{8}-[0-9A-F]{8}|PM-[a-f0-9-]{12})")?raw:scrub(raw);
        var id=identity(actor);
        String role=(String)id.get("role_code");
        allow(Set.of("CHIEF","TECH","PATROL","LEAD").contains(role));
        require(Set.of("查手册","相似案例","排查建议","报修草稿","维修总结","指标查询","月报草稿").contains(task),"请选择支持的任务");
        var refs=new ArrayList<Entry>();
        String answer="授权范围内证据不足，请补充设备、故障现象或工单编号。",engine="本地资料库";
        if(task.equals("指标查询")||task.equals("月报草稿")){
            allow(Set.of("CHIEF","LEAD").contains(role));
            LocalDate now=LocalDate.now(MonitorMetrics.ZONE);
            YearMonth month=YearMonth.from(now).minusMonths(q.matches(".*上个?月.*")?1:0);
            if(q.matches(".*(故障率|维修时长|新增|验收|工单|月报).*")&&!q.matches(".*(去年|年报|年度|本周|上周|季度|昨天|今日|今天|上个月前|[0-9]).*")){
                LocalDate end=month.atEndOfMonth().isAfter(now)?now:month.atEndOfMonth();
                var report=metrics.report(actor,role,month.atDay(1),end,"");
                String fact="新增 "+report.get("created")+" 单，验收 "+report.get("accepted")+" 单，设备故障率 "+
                    (report.get("faultRate")==null?"无样本":report.get("faultRate")+"%")+"，平均维修时长 "+
                    (report.get("repairMinutes")==null?"无样本":report.get("repairMinutes")+" 分钟");
                refs.add(new Entry("运营大屏",month.atDay(1)+" 至 "+end,"",fact));
                answer=(task.startsWith("月报")?"月报草稿 · ":"")+month+" · "+fact+"。";
                engine="授权报表";
                if(task.equals("月报草稿")){
                    if(rank(q,refs)==null){engine="本地报表 · 降级";answer="模型不可用，草稿功能已关闭。可展开下方报表核实指标。";}
                    else engine="本地 Qwen · 报表摘要";
                }
            }else answer="支持本月或上月的故障率、工单数、验收数和维修时长。请明确指标。";
        }else{
            boolean cases=task.equals("相似案例")||task.equals("维修总结");
            if(!cases)for(var entry:manuals)if(Arrays.stream(entry.keys().split(" ")).anyMatch(q::contains))refs.add(new Entry(entry.id()+" · v1",entry.title(),entry.keys(),entry.excerpt()));
            if(!task.equals("查手册")){
                var records=db.rows("""
                    select w.id,w.no,w.device_code,w.category,w.description,e.note,d.model from work_order w
                    join device d on d.code=w.device_code
                    join staff s on s.username=? and s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
                    join order_event e on e.id=(select max(x.id) from order_event x where x.order_id=w.id and x.action='提交完工')
                    where w.status='已验收' and (s.role_code in ('CHIEF','LEAD') or (s.role_code='TECH' and w.assignee=s.username)
                     or (s.role_code='PATROL' and w.reporter=s.username)) order by w.id desc limit 500""",actor);
                for(var row:records){
                    String no=row.get("no").toString(),code=row.get("device_code").toString(),description=row.get("description").toString();
                    boolean related=manuals.stream().flatMap(m->Arrays.stream(m.keys().split(" "))).anyMatch(k->q.contains(k)&&description.contains(k));
                    boolean sameModel=row.get("model")!=null&&!row.get("model").toString().isBlank()&&q.contains(row.get("model").toString());
                    if(q.equals(no)||(!task.equals("维修总结")&&(q.contains(code)||sameModel||related||description.contains(q)))){
                        StringBuilder details=new StringBuilder(description+"。完工记录："+row.get("note"));
                        if(task.equals("维修总结")){
                            for(var event:db.rows("select action,note from order_event where order_id=? and action in ('退回返修','验收通过') order by id",row.get("id")))
                                details.append("。").append(event.get("action")).append("：").append(event.get("note"));
                            for(var item:db.rows("select part_code,-sum(delta) as qty from stock_movement where order_id=? group by part_code",row.get("id")))
                                details.append("。净领用 ").append(item.get("part_code")).append(" × ").append(item.get("qty"));
                        }
                        Entry entry=new Entry(no,code+" · "+Objects.toString(row.get("model"),"型号待核对")+" · "+row.get("category"),"",scrub(details.toString()));
                        if(sameModel)refs.addFirst(entry);else refs.add(entry);
                        if(refs.size()>=6)break;
                    }
                }
            }
            if(!refs.isEmpty()){
                Integer best=rank(q,refs);
                engine=best==null?"本地检索 · 降级":"本地 Qwen 证据排序";
                if(best!=null)Collections.swap(refs,0,best);
                Entry ref=refs.getFirst();
                answer=switch(task){
                    case "报修草稿"->"待核实情况："+q+"。建议分类："+(q.contains("渗漏")||q.contains("漏水")?"管路渗漏":"运行异常")+"。优先级待现场负责人确认。待补录设备编号、时间与现场记录。参考 "+ref.id()+"，"+ref.excerpt();
                    case "维修总结"->"已验收 · "+ref.id()+" · "+ref.excerpt();
                    case "排查建议"->"请核对 "+ref.id()+" 的适用条件。"+ref.excerpt();
                    default->ref.title()+" · "+ref.excerpt();
                };
                if(best==null&&Set.of("报修草稿","维修总结").contains(task))answer="模型不可用，草稿功能已关闭。请展开下方参考资料核实。";
            }
        }
        allow(id.equals(identity(actor)));
        return Map.of("engine",engine,"answer",answer,"sources",refs);
    }
}
