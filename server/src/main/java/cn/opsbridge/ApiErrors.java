package cn.opsbridge;

import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler({IllegalArgumentException.class,ResponseStatusException.class,DataAccessException.class,
                       org.springframework.web.multipart.MaxUploadSizeExceededException.class})
    ResponseEntity<?> handle(Exception ex,HttpServletRequest req){
        int status=400;
        String msg="请检查输入内容";
        if(ex instanceof ResponseStatusException se){status=se.getStatusCode().value();msg=se.getReason();}
        else if(ex instanceof DataAccessException){status=409;msg="数据冲突，请刷新后核对记录";}
        else if(ex instanceof IllegalArgumentException){msg=ex.getMessage();}
        else msg="文件过大";
        String code=switch(status){
            case 403->"ACCESS_DENIED";
            case 409->msg!=null && msg.startsWith("库存不足")?"STOCK_SHORTAGE":
                "请先结清领料申请".equals(msg)?"MATERIAL_PENDING":"CONFLICT";
            default->"INVALID_INPUT";
        };
        return ResponseEntity.status(status).body(Map.of("message",msg==null?"请求失败":msg,"code",code,
            "requestId",String.valueOf(req.getAttribute("requestId"))));
    }
}
