package com.venfit.backend.common;


/** 공통 성공 형식 {"data": ...} */
public record Data<T>(T data) {
}
