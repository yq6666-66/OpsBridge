package cn.opsbridge;

import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static cn.opsbridge.Db.*;

/** Manual publication is a supervisor action, independent of the read-only assistant. */
@RestController
@RequestMapping("/api/v1/manuals")
class ManualLibrary {
    private final Db db;
    ManualLibrary(Db db){this.db=db;}

    private static final String SCOPE="""
        from knowledge_manual m join knowledge_revision r on r.manual_id=m.id and r.revision=m.latest
        join staff s on s.username=? and s.enabled=true and s.site_code=m.site_code
        where s.role_code in ('CHIEF','LEAD','PATROL','TECH') and m.enabled=true
        and (s.area_scope='*' or m.area='*' or m.area=s.area_scope)
        and (s.role_code='CHIEF' or m.audience='ALL' or s.role_code=m.audience)
        """;

    private Map<String,Object> supervisor(String actor,boolean write){
        var scope=db.one("select role_code,site_code,area_scope from staff where username=? and enabled=true"+
                (write?" for update":""),actor);
        allow("CHIEF".equals(scope.get("role_code")));
        return scope;
    }

    @GetMapping
    @Transactional(readOnly=true)
    Map<String,Object> list(Authentication auth){
        var user=supervisor(auth.getName(),false);
        var area=user.get("area_scope");
        return Map.of("site",user.get("site_code"),"area",area,"items",db.rows("""
            select m.id,m.manual_code as code,m.title,m.audience,m.area,m.latest,m.enabled,m.changed_at as changedAt,
                r.section_name as section,r.keywords
            from knowledge_manual m join knowledge_revision r on r.manual_id=m.id and r.revision=m.latest
            where m.site_code=? and (?='*' or m.area=?) order by m.changed_at desc,m.id desc
            """,user.get("site_code"),area,area));
    }

    private String label(Map<String,Object> data,String name,int limit){
        String value=text(data,name);
        require(value.length()<=limit && value.chars().noneMatch(Character::isISOControl)
                && KnowledgeApi.scrub(value).equals(value),"标题、关键词或章节过长，或含敏感信息");
        return value;
    }

    @PostMapping
    @Transactional
    Map<String,Object> publish(Authentication auth,@RequestBody Map<String,Object> data){
        String actor=auth.getName();
        var user=supervisor(actor,true);
        String area=text(data,"area"),code=text(data,"code").toUpperCase(Locale.ROOT);
        String title=label(data,"title",120),section=label(data,"section",80),keys=label(data,"keywords",300);
        String audience=text(data,"audience");
        require(code.matches("[A-Z][A-Z0-9_-]{1,39}")&&!code.startsWith("OB-M"),"编号须以字母开头，限 2 至 40 个字母、数字、横线或下划线，OB-M 为内置编号");
        require(Set.of("*","A区","B区","设备间").contains(area)&&Set.of("CHIEF","TECH","PATROL","LEAD","ALL").contains(audience),"请核对区域和岗位");
        allow("*".equals(user.get("area_scope"))||area.equals(user.get("area_scope")));
        require(Boolean.TRUE.equals(data.get("authorized")),"请确认资料已获授权并完成脱敏");
        require(data.get("content") instanceof String value && !value.isBlank() && value.length()<=24000,
                "每个章节须有正文，最多 24000 字符");
        String content=data.get("content").toString().strip();
        require(content.chars().noneMatch(c->Character.isISOControl(c)&&c!='\n'&&c!='\r'&&c!='\t')
                && KnowledgeApi.scrub(content).equals(content),"正文中含敏感信息或控制字符，请先脱敏");
        String[] keywords=keys.split("[\\s,，、]+");
        require(keywords.length>0 && keywords.length<=20 && Arrays.stream(keywords).allMatch(k->k.length()>=2&&k.length()<=40),
                "请填写 1 至 20 个关键词，每个 2 至 40 字");
        long id;
        int version=1;
        if(data.containsKey("id")){
            id=positive(data,"id");
            var old=lock(actor,user,id);
            require(area.equals(old.get("area"))&&code.equals(old.get("manual_code")),"版本须沿用原手册编号和区域");
            require(old.get("latest").equals(positive(data,"version")),"版本已变化，请刷新");
            version=(int)old.get("latest")+1;
            db.run("update knowledge_manual set latest=?,title=?,audience=?,enabled=true,changed_by=?,changed_at=current_timestamp(3) where id=?",
                    version,title,audience,actor,id);
        }else{
            id=db.insert("""
                    insert into knowledge_manual(site_code,area,manual_code,title,audience,latest,enabled,changed_by)
                    values(?,?,?,?,?,1,true,?)
                    """,user.get("site_code"),area,code,title,audience,actor);
        }
        db.run("insert into knowledge_revision(manual_id,revision,title,audience,keywords,section_name,content,author) values(?,?,?,?,?,?,?,?)",
                id,version,title,audience,String.join(" ",keywords),section,content,actor);
        return Map.of("id",id,"version",version);
    }

    private Map<String,Object> lock(String actor, Map<String,Object> user,long id){
        var row=db.rows("select area,manual_code,latest,enabled from knowledge_manual where id=? and site_code=? for update",
                id,user.get("site_code"));
        allow(!row.isEmpty() && ("*".equals(user.get("area_scope"))||user.get("area_scope").equals(row.getFirst().get("area"))));
        return row.getFirst();
    }

    @PostMapping("/{id}/withdraw")
    @Transactional
    void withdraw(Authentication auth,@PathVariable long id,@RequestBody Map<String,Object> data){
        String actor=auth.getName();
        var current=lock(actor,supervisor(actor,true),id);
        require(current.get("latest").equals(positive(data,"version")),"版本已变化，请刷新");
        db.run("update knowledge_manual set enabled=false,changed_by=?,changed_at=current_timestamp(3) where id=? and enabled=true",actor,id);
    }

    @GetMapping("/{id}/{version}")
    Map<String,Object> read(Authentication auth,@PathVariable long id,@PathVariable int version){
        var rows=db.rows("select m.manual_code as code,m.latest as revision,m.title,r.section_name as section,r.content "+
                SCOPE+" and m.id=? and m.latest=?",auth.getName(),id,version);
        allow(!rows.isEmpty());
        return rows.getFirst();
    }

    void verify(String actor,long id,int version){
        allow(!db.rows("select 1 "+SCOPE+" and m.id=? and m.latest=?",actor,id,version).isEmpty());
    }

    List<KnowledgeApi.Entry> find(String actor,String query){
        String q=query.toLowerCase(Locale.ROOT);
        // Select only authorized metadata first. Load at most four matched chapters.
        var metadata=db.rows("select m.id,m.manual_code,m.latest,m.title,r.section_name,r.keywords "+
                SCOPE+" order by m.changed_at desc,m.id desc",actor);
        record Hit(Map<String,Object> row,int score,String matched){}
        var hits=new ArrayList<Hit>();
        for(var row:metadata){
            int score=0;
            String best="";
            for(String token:(row.get("keywords")+" "+row.get("manual_code")+" "+row.get("title")).split(" ")){
                if(token.length()>=2&&q.contains(token.toLowerCase(Locale.ROOT))){
                    score+=token.length();
                    if(token.length()>best.length())best=token;
                }
            }
            if(score>0)hits.add(new Hit(row,score,best));
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed());
        var refs=new ArrayList<KnowledgeApi.Entry>();
        for(var hit:hits.stream().limit(4).toList()){
            var row=hit.row();
            long id=((Number)row.get("id")).longValue();
            int version=(int)row.get("latest");
            var docs=db.rows("select r.content "+SCOPE+" and m.id=? and m.latest=?",actor,id,version);
            if(docs.isEmpty())continue;
            String chapter=docs.getFirst().get("content").toString();
            int location=chapter.indexOf(hit.matched());
            int from=Math.max(0,location-80);
            int to=Math.min(chapter.length(),from+400);
            String passage=chapter.substring(from,to);
            refs.add(new KnowledgeApi.Entry(row.get("manual_code")+" · "+row.get("section_name")+" · v"+version,
                    row.get("title").toString(),"",passage,id,version));
        }
        return refs;
    }
}
