package cn.opsbridge;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import tools.jackson.databind.ObjectMapper;

class LocalModelIT {
    @Test void localRankingUsesOnlyTheAllowedIndices(){
        KnowledgeApi assistant=new KnowledgeApi(null,null,new ObjectMapper());
        assistant.enabled=true;
        assistant.url="http://127.0.0.1:11434";
        Integer single=assistant.rank("水温波动",List.of(KnowledgeApi.manuals.get(1)));
        assertEquals(0,single);
        Integer selected=assistant.rank("水温异常",KnowledgeApi.manuals);
        assertNotNull(selected);
        System.out.println("Qwen selected reference "+KnowledgeApi.manuals.get(selected).id());
        assertEquals(1,selected);
    }
}
