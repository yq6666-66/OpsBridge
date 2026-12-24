package cn.opsbridge;

import java.util.*;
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
class ManualLibraryTest {
    @Autowired ManualLibrary library;
    @Autowired KnowledgeApi knowledge;
    @Autowired Db db;

    @Test void withdrawalDuringRankingDiscardsEvenAnOtherwiseAuthorizedAnswer(){
        var editor=new TestingAuthenticationToken("chief","","ROLE_CHIEF");
        var reader=new TestingAuthenticationToken("tech","","ROLE_TECH");
        var chapter=library.publish(editor,Map.of(
                "code","UNIT-K9","title","测试交接卡","keywords","珊瑚演练",
                "area","A区","audience","TECH","section","试验章节",
                "content","珊瑚演练步骤已更新。","authorized",true));
        long id=((Number)chapter.get("id")).longValue();
        var answer=new KnowledgeApi(db,knowledge.metrics,knowledge.json,library){
            @Override Integer rank(String query,List<Entry> refs){
                assertEquals(id,refs.getFirst().manualId().longValue());
                library.withdraw(editor,id,Map.of("version",1));
                return 0;
            }
        };
        var denied=assertThrows(ResponseStatusException.class,()->answer.ask(reader,
                Map.of("task","排查建议","query","珊瑚演练")));
        assertEquals(403,denied.getStatusCode().value());
        assertEquals(403,assertThrows(ResponseStatusException.class,()->library.read(reader,id,1)).getStatusCode().value());
        assertTrue(library.find("tech","珊瑚演练").isEmpty());
    }
}
