package cn.opsbridge;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Public fault categories only. Writes and validation always consult MySQL. */
@Service
class CatalogCache {
    record Category(String name,boolean enabled){}
    private final String prefix="ops:categories:"+UUID.randomUUID()+":";
    private final StringRedisTemplate cache;
    private final Db db;
    private final ObjectMapper json;
    private final boolean enabled;

    CatalogCache(StringRedisTemplate cache,Db db,ObjectMapper json,@Value("${ops.cache:true}") boolean enabled){
        this.cache=cache;this.db=db;this.json=json;this.enabled=enabled;
    }
    List<Category> categories(){
        if(!enabled)return read();
        String key=prefix+db.jdbc.queryForObject("select coalesce(max(id),0) from config_revision where kind='故障分类'",Long.class);
        try{
            String value=cache.opsForValue().get(key);
            if(value!=null)return List.of(json.readValue(value,Category[].class));
        }catch(RuntimeException unavailable){return read();}
        var entries=read();
        try{cache.opsForValue().set(key,json.writeValueAsString(entries),Duration.ofMinutes(3));}
        catch(RuntimeException ignored){ /* MySQL result remains valid. */ }
        return entries;
    }
    private List<Category> read(){
        return db.jdbc.query("select name,enabled from category order by name",
            (rs,i)->new Category(rs.getString("name"),rs.getBoolean("enabled")));
    }
}
