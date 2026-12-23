package cn.opsbridge;

import java.net.URI;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.annotation.PreDestroy;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;

@Component
public class MonitorMqtt implements MqttCallback {
    private static final Logger log=LoggerFactory.getLogger(MonitorMqtt.class);
    private final MonitorService monitor;
    private final ObjectMapper mapper;
    private final AtomicLong invalid=new AtomicLong();
    private final ScheduledExecutorService executor=Executors.newSingleThreadScheduledExecutor(
        r->Thread.ofPlatform().name("monitor-mqtt").daemon().unstarted(r));
    private volatile MqttClient client;
    private volatile boolean subscribed;
    @Value("${MQTT_URL:}") String url;
    @Value("${MQTT_USER:}") String user;
    @Value("${MQTT_PASSWORD:}") String password;
    @Value("${MQTT_ENV:demo}") String env;
    MonitorMqtt(MonitorService monitor,ObjectMapper mapper){this.monitor=monitor;this.mapper=mapper;}

    String state(){
        return url.isBlank()?"未启用":subscribed?"已连接":"未连接";
    }

    @Order(200)
    @EventListener(ApplicationReadyEvent.class)
    public void start(){
        if(url.isBlank())return;
        URI uri=URI.create(url);
        boolean loopback=java.util.Set.of("127.0.0.1","localhost","[::1]").contains(uri.getHost());
        if(!env.matches("[a-zA-Z0-9_-]{1,24}") || user.isBlank() || password.isBlank() ||
            !("ssl".equals(uri.getScheme()) || loopback && "tcp".equals(uri.getScheme())))
            throw new IllegalArgumentException("请配置 MQTT 身份及环境。非本机连接必须启用 TLS");
        executor.scheduleWithFixedDelay(this::connect,0,10,TimeUnit.SECONDS);
    }

    private void connect(){
        try{
            if(client==null){
                client=new MqttClient(url,"opsbridge-"+env,new MemoryPersistence());
                client.setCallback(this);
                client.setTimeToWait(6000);
            }
            if(!client.isConnected()){
                subscribed=false;
                MqttConnectOptions options=new MqttConnectOptions();
                options.setCleanSession(false);
                options.setConnectionTimeout(5);
                options.setKeepAliveInterval(20);
                options.setUserName(user);
                options.setPassword(password.toCharArray());
                options.setHttpsHostnameVerificationEnabled(true);
                client.connect(options);
            }
            if(!subscribed){
                client.subscribe("opsbridge/"+env+"/points/+/readings",1);
                subscribed=true;
                log.info("MQTT 订阅就绪，环境 {}",env);
            }
        }catch(MqttException e){
            subscribed=false;
            log.warn("MQTT 暂未就绪，原因码 {}，十秒后重试",e.getReasonCode());
        }
    }

    @Override public void messageArrived(String topic,MqttMessage message){
        String[] parts=topic.split("/",-1);
        if(parts.length!=5 || !"opsbridge".equals(parts[0]) || !env.equals(parts[1]) ||
            !"points".equals(parts[2]) || !"readings".equals(parts[4]) ||
            !parts[3].matches("[A-Z0-9_-]{1,40}") || message.getPayload().length>4096 || message.isRetained()){
            reject();return;
        }
        try {
            monitor.receive(parts[3],mapper.readValue(message.getPayload(),MonitorService.Reading.class));
        } catch(ResponseStatusException | JacksonException | IllegalArgumentException badSample){
            reject();
        }
    }
    private void reject(){
        long rejected=invalid.incrementAndGet();
        if(rejected==1 || rejected%100==0) log.warn("已拒绝 {} 条无效测点消息",rejected);
    }
    @Override public void connectionLost(Throwable cause){subscribed=false;}
    @Override public void deliveryComplete(IMqttDeliveryToken t){}
    @PreDestroy public void stop(){
        executor.shutdownNow();
        if(client==null)return;
        try{
            if(client.isConnected())client.disconnectForcibly(1000,1000);
            client.close(true);
        }catch(MqttException e){log.warn("MQTT 关闭原因码 {}",e.getReasonCode());}
    }
}
