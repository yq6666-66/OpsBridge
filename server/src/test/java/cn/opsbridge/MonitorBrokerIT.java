package cn.opsbridge;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit local broker check: mvn test -Dtest=MonitorBrokerIT */
@SpringBootTest(properties={
        "MQTT_URL=tcp://127.0.0.1:11883","MQTT_ENV=demo","MQTT_USER=bridge"
})
@ActiveProfiles("test")
class MonitorBrokerIT {
    @Autowired MonitorMqtt mqtt;
    @Autowired Db db;

    int count(String table,String filter){
        return db.jdbc.queryForObject("select count(*) from "+table+" where "+filter,Integer.class);
    }
    void await(BooleanSupplier ready,String reason) throws InterruptedException {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
        while(!ready.getAsBoolean()){
            if(System.nanoTime()>until) fail(reason);
            Thread.sleep(100);
        }
    }
    @Test void brokerToRuleEngine() throws Exception {
        await(()->"已连接".equals(mqtt.state()),"演示代理未连接");
        String path=System.getProperty("simulator","../simulator/publish.py");
        var builder=new ProcessBuilder(System.getProperty("python","python"),"-X","utf8",
                new File(path).getAbsolutePath(),"--send");
        builder.environment().remove("MQTT_PASSWORD");
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process publishing=builder.start();
        if(!publishing.waitFor(45,TimeUnit.SECONDS)){
            publishing.destroyForcibly();
            fail("模拟器发送超时");
        }
        assertEquals(0,publishing.exitValue());
        await(()->count("monitor_reading","applied")>=54,"采集未完成");
        assertEquals(54,count("monitor_reading","1=1"));
        assertEquals(6,count("monitor_alarm","1=1"));
        assertEquals(6,count("monitor_alarm","restored_ms is not null"));
        assertEquals(6,count("monitor_point","active_id is null and latest is not null"));
        System.out.println("Broker verification OK: applied=54 alarms=6 restored=6 active=0");
    }
}
