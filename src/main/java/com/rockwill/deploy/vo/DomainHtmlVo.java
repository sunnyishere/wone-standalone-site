package com.rockwill.deploy.vo;

import lombok.Data;

import java.util.Date;
import java.util.Map;

@Data
public class DomainHtmlVo {
    private String htmlContent;
    private Integer totalPages;
    private Map<String, Object> modelMap;
    private int httpErrCode;
    private Date detailUpdated;

}
