package cn.opsbridge;

import com.baomidou.mybatisplus.annotation.*;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface DeviceMapper extends BaseMapper<DeviceMapper.Device> {
    @TableName("device")
    class Device {
        @TableId(type=IdType.INPUT) public String code;
        public String name;
        public String model;
        public String area;
        public String status;
    }
}
