package cn.opsbridge;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class ImplementationAccessTest {
    @Autowired ImplementationApi api;
    @Autowired Db db;

    @Test void temporaryImporterSeesOnlyOwnBatchesAndLosesAccessAtExpiry(){
        var setup=new TestingAuthenticationToken("setup","","ROLE_IMPLEMENTER");
        db.run("update staff set import_until=? where username='setup'",Timestamp.from(Instant.now().plusSeconds(60)));
        for(String user:new String[]{"admin","setup"}){
            db.run("""
                insert into import_batch(batch_id,operator_name,template_type,template_version,file_digest,
                  content,status,version,row_count,error_count) values(?,?,'DEVICE','1',?,?,'READY',1,1,0)
                ""","batch-"+user,user,"0".repeat(64),new byte[]{1});
        }
        var view=api.view(setup);
        assertTrue(view.get("batches").toString().contains("batch-setup"));
        assertFalse(view.get("batches").toString().contains("batch-admin"));
        for(String key:new String[]{"owners","issues","events"})assertFalse(view.containsKey(key));
        assertEquals(403,assertThrows(ResponseStatusException.class,()->
                api.save(setup,Map.of(),"test",null)).getStatusCode().value());
        db.run("update staff set import_until=current_timestamp where username='setup'");
        assertEquals(403,assertThrows(ResponseStatusException.class,()->api.view(setup)).getStatusCode().value());
    }
}
