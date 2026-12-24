package cn.opsbridge;

import java.awt.image.BufferedImage;
import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.LongSupplier;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static cn.opsbridge.Db.*;

@RestController
@RequestMapping("/api/v1/asset-life")
class AssetLifeApi {
    private final Db db;
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    AssetLifeApi(Db db){this.db=db;}

    private Map<String,Object> access(String actor,String code,boolean write) {
        var rows=db.rows("""
            select d.code,d.area,d.site_code,d.lifecycle,cast(d.next_due as char(10)) next_due,
                   cast(d.enabled_on as char(10)) enabled_on,d.status,
                   s.role_code,s.area_scope from device d
            join staff s on s.site_code=d.site_code and (s.area_scope='*' or s.area_scope=d.area)
            where d.code=? and s.username=? and s.enabled=true and s.role_code in ('CHIEF','LEAD','ADMIN')
            """+(write?" for update":""),code,actor);
        allow(rows.size()==1);
        var item=rows.getFirst();
        if(write)allow("CHIEF".equals(item.get("role_code")));
        return item;
    }

    record Value(long elapsed, BigDecimal accumulated, BigDecimal remaining) {}
    static Value valuation(LocalDate start, LocalDate today, BigDecimal cost, BigDecimal residual, int months) {
        // Depreciation starts in the calendar month following capitalization.
        long elapsed=Math.clamp(ChronoUnit.MONTHS.between(YearMonth.from(start),YearMonth.from(today)),0,months);
        var amount=cost.subtract(residual).multiply(BigDecimal.valueOf(elapsed))
                .divide(BigDecimal.valueOf(months),2,RoundingMode.HALF_UP);
        return new Value(elapsed,amount,cost.subtract(amount));
    }

    @GetMapping("/{code}")
    @Transactional(readOnly=true)
    Map<String,Object> view(Authentication auth,@PathVariable String code) {
        String actor=auth.getName();
        var asset=access(actor,code,false);
        boolean manager="CHIEF".equals(asset.get("role_code"));
        boolean move=manager && "*".equals(asset.get("area_scope"));
        boolean price=manager && db.canPrice(actor);
        LocalDate today=LocalDate.now(ZONE);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("canMove",move);
        result.put("price",price);
        result.put("asset",asset);
        result.put("asOf",today);
        var status=db.one("""
            select (select count(*) from work_order where device_code=? and status<>'已验收') openOrders,
              (select count(*) from inspection_task where device_code=? and status='待巡检') tasks,
              (select count(*) from monitor_point where device_code=? and active_id is not null) alarms
            """,code,code,code);
        result.put("indicators",status);
        var profiles=db.rows("""
            select id,serial_no,cast(warranty_until as char(10)) warranty_until,
                   cast(capitalized_on as char(10)) capitalized_on,cost,residual,useful_months,actor,saved_at
            from asset_profile where device_code=? order by id desc limit 1
            """,code);
        if(!profiles.isEmpty()){
            var row=profiles.getFirst();
            if(price){
                result.put("value",valuation(LocalDate.parse(row.get("capitalized_on").toString()),today,
                        (BigDecimal)row.get("cost"),(BigDecimal)row.get("residual"),(Integer)row.get("useful_months")));
            } else {
                row.keySet().retainAll(Set.of("serial_no","warranty_until"));
            }
            result.put("profile",row);
        }
        if(price){
            result.put("images",db.rows("""
                select id,label,media_type,digest,octet_length(content) bytes,actor,stored_at
                from asset_image where device_code=? order by id desc
                """,code));
            result.put("versions",db.rows("""
                select id,cost,residual,useful_months,actor,saved_at from asset_profile
                where device_code=? order by id desc limit 20
                """,code));
        }
        if("*".equals(asset.get("area_scope"))){
            result.put("moves",db.rows("""
                select id,from_area,to_area,reason,actor,moved_at from asset_relocation
                where device_code=? order by id desc limit 100
                """,code));
        }
        return result;
    }

    private static String hash(byte[] data) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    // Call inside the device lock and after checking current permissions, even for a replay.
    private Map<String,Long> execute(String actor,String code,String key,String operation,
                                     String data,LongSupplier action) {
        require(key.matches("[A-Za-z0-9_-]{8,80}"),"操作标识无效");
        String digest=hash(data.getBytes(StandardCharsets.UTF_8));
        var found=db.rows("select * from asset_command where actor=? and request_key=?",actor,key);
        if(!found.isEmpty()){
            var r=found.getFirst();
            require(code.equals(r.get("device_code")) && operation.equals(r.get("operation"))
                    && digest.equals(r.get("payload_hash")),"同一操作标识不能更换内容");
            return Map.of("id",((Number)r.get("record_id")).longValue());
        }
        long id=action.getAsLong();
        db.run("""
                insert into asset_command(actor,request_key,device_code,operation,payload_hash,record_id)
                values(?,?,?,?,?,?)
                """,actor,key,code,operation,digest,id);
        return Map.of("id",id);
    }

    private static LocalDate date(Map<String,Object> b,String name){
        try{return LocalDate.parse(text(b,name));}
        catch(DateTimeException e){throw new IllegalArgumentException("请填写有效日期");}
    }
    private static BigDecimal money(Map<String,Object> b,String field){
        String amount=String.valueOf(b.get(field));
        require(amount.matches("\\d{1,12}(\\.\\d{1,2})?"),"金额最多 12 位整数和 2 位小数");
        return new BigDecimal(amount);
    }
    private static long revision(Map<String,Object> b){
        Object v=b.get("revision");
        require((v instanceof Integer || v instanceof Long) && ((Number)v).longValue()>=0,"请刷新设备档案");
        return ((Number)v).longValue();
    }

    @PostMapping("/{code}/profile")
    @Transactional
    Map<String,Long> profile(Authentication auth,@PathVariable String code,@RequestHeader("Idempotency-Key") String key,
                             @RequestBody Map<String,Object> b){
        String actor=auth.getName();
        var d=access(actor,code,true);
        allow(db.canPrice(actor));
        String serial=text(b,"serial");
        LocalDate start=date(b,"start"),warranty=date(b,"warranty");
        var cost=money(b,"cost");
        var residual=money(b,"residual");
        int months=positive(b,"months");
        long revision=revision(b);
        require(serial.length()<=80 && months<=600 && cost.signum()>0 && cost.compareTo(residual)>=0,
                "请核对序列号、原值、残值和折旧月数");
        require(start.getYear()>=1900 && !start.isAfter(LocalDate.now(ZONE)) && !warranty.isBefore(start)
                && warranty.getYear()<=9999,"请核对入账日期和保修截止日");
        return execute(actor,code,key,"profile",List.of(revision,start,warranty,cost,residual,months,serial).toString(),()->{
            require(!"已报废".equals(d.get("lifecycle")),"报废设备只能查阅历史");
            long latest=db.jdbc.queryForObject("select coalesce(max(id),0) from asset_profile where device_code=?",Long.class,code);
            require(revision==latest,"设备档案已变更，请刷新核对");
            return db.insert("""
                insert into asset_profile(device_code,serial_no,warranty_until,capitalized_on,cost,residual,useful_months,actor)
                values(?,?,?,?,?,?,?,?)
                """,code,serial,warranty,start,cost,residual,months,actor);
        });
    }

    @PostMapping("/{code}/move")
    @Transactional
    Map<String,Long> move(Authentication auth,@PathVariable String code,@RequestHeader("Idempotency-Key") String key,
                          @RequestBody Map<String,Object> b){
        String actor=auth.getName();
        var d=access(actor,code,true);
        allow("*".equals(d.get("area_scope")));
        String from=text(b,"from"),to=text(b,"to"),reason=text(b,"reason");
        long revision=revision(b);
        require(Set.of("A区","B区","设备间").contains(to) && !to.equals(from) && reason.length()<=240,"请核对区域及调区原因");
        return execute(actor,code,key,"move",List.of(revision,from,to,reason).toString(),()->{
            require(!"已报废".equals(d.get("lifecycle")),"报废设备只能查阅历史");
            long latest=db.jdbc.queryForObject("select coalesce(max(id),0) from asset_relocation where device_code=?",Long.class,code);
            require(revision==latest && from.equals(d.get("area")),"设备位置已变更，请刷新核对");
            require(db.rows("select id from work_order where device_code=? and status<>'已验收' limit 1 for update",code).isEmpty(),"请先结清未验收工单");
            require(db.rows("select id from inspection_task where device_code=? and status='待巡检' limit 1 for update",code).isEmpty(),"请先完成巡检任务");
            require(db.rows("select code from monitor_point where device_code=? and active_id is not null limit 1 for update",code).isEmpty(),"存在未恢复告警，请先处理");
            db.run("""
                insert into asset_order_origin(order_id,site_code,area)
                select w.id,?,? from work_order w left join asset_order_origin a on a.order_id=w.id
                where w.device_code=? and a.order_id is null
                """,d.get("site_code"),from,code);
            db.run("update device set area=? where code=?",to,code);
            return db.insert("""
                insert into asset_relocation(device_code,site_code,from_area,to_area,reason,actor)
                values(?,?,?,?,?,?)
                """,code,d.get("site_code"),from,to,reason,actor);
        });
    }

    record Image(byte[] data,String mediaType) {}
    static Image sanitize(MultipartFile file) {
        require(!file.isEmpty() && file.getSize()<=2097152,"单张图片限 2 MiB");
        try(var input=new MemoryCacheImageInputStream(file.getInputStream())){
            var readers=ImageIO.getImageReaders(input);
            require(readers.hasNext(),"无法识别图片");
            var reader=readers.next();
            try {
                String format=reader.getFormatName().toLowerCase(Locale.ROOT);
                require(Set.of("jpeg","png").contains(format),"仅支持 JPG、PNG 图片");
                reader.setInput(input,true,true);
                long w=reader.getWidth(0),h=reader.getHeight(0);
                require(w>0 && h>0 && w<=4096 && h<=4096 && w*h<=6000000,"最长边限 4096 像素，总像素限 600 万");
                BufferedImage clean=reader.read(0);
                var output=new ByteArrayOutputStream();
                require(ImageIO.write(clean,format,output) && output.size()<=2097152,"处理后图片超过限制，请压缩");
                return new Image(output.toByteArray(),"image/"+format);
            }finally{reader.dispose();}
        }catch(IOException|IllegalArgumentException e){throw new IllegalArgumentException("图片无效或损坏");}
    }

    @PostMapping("/{code}/images")
    @Transactional
    Map<String,Long> upload(Authentication auth,@PathVariable String code,@RequestHeader("Idempotency-Key") String key,
                           @RequestParam("file") MultipartFile file,@RequestParam String label) {
        String actor=auth.getName();
        var d=access(actor,code,true);
        allow(db.canPrice(actor));
        require(!label.isBlank() && label.length()<=100,"请填写附件说明，最多 100 字");
        var image=sanitize(file);
        String digest=hash(image.data());
        return execute(actor,code,key,"image",digest+label,()->{
            require(!"已报废".equals(d.get("lifecycle")),"报废设备只能查阅历史");
            require(db.jdbc.queryForObject("select count(*) from asset_image where device_code=?",Integer.class,code)<30,"每台设备最多 30 张附件");
            require(db.rows("select id from asset_image where device_code=? and digest=?",code,digest).isEmpty(),"此图片已存档");
            return db.insert("""
              insert into asset_image(device_code,label,media_type,digest,content,actor)
              values(?,?,?,?,?,?)
              """,code,label.trim(),image.mediaType(),digest,image.data(),actor);
        });
    }

    @GetMapping("/{code}/images/{id}")
    @Transactional(readOnly=true)
    ResponseEntity<byte[]> download(Authentication auth,@PathVariable String code,@PathVariable long id){
        String actor=auth.getName();
        access(actor,code,false);
        allow(db.canPrice(actor));
        var row=db.one("select media_type,content,digest from asset_image where device_code=? and id=?",code,id);
        byte[] data=(byte[])row.get("content");
        require(hash(data).equals(row.get("digest")),"附件校验失败");
        String name="asset-"+id+("image/png".equals(row.get("media_type"))?".png":".jpg");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename="+name).body(data);
    }
}
