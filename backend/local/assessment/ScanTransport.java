package com.miyu.backend.security;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 仅供 scan_transport.py 在一次性服务中执行。沿用原传输夹具的临时信任根、主机名验证和合成登录。
 * 读取顺序为 scanBeforeCommit → upload → send，所有包含字节或业务编号的比较均使用固定诊断。
 */
@EnabledIfEnvironmentVariable(named="MIYU_SCAN_TRANSPORT",matches="true")
@ActiveProfiles({"mysql","https"})
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties="miyu.https.demo=true")
class ScanTransport {
    @LocalServerPort int port;
    @Autowired LocalSessions sessions;
    @Autowired Environment env;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient db;
    private final SecurityTransportDrill service = new SecurityTransportDrill();
    private String authorization;
    private final java.util.Set<String> traces = new java.util.HashSet<>();

    private static void require(boolean valid,String key) {
        if (!valid) throw new AssertionError("SCAN_CHECK "+key);
    }

    /** 每次写入都按追踪号查询真实提交后的业务审计，仅核对枚举和数量。 */
    private JsonNode send(HttpClient client,String path,String kind,byte[] data,int expected,String action) throws Exception {
        var request = service.request("https",path).header("Authorization",authorization)
                .header("Origin","https://127.0.0.1:"+port).header("Content-Type",kind)
                .POST(HttpRequest.BodyPublishers.ofByteArray(data)).build();
        var reply=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        require(reply.sslSession().orElseThrow().getProtocol().equals("TLSv1.3"),"protocol");
        require(reply.statusCode()==expected,"status"+reply.statusCode());
        require(reply.headers().firstValue("Cache-Control").orElse("").contains("no-store"),"private");
        String trace=reply.headers().firstValue("X-Request-Id").orElseThrow();
        require(traces.add(trace),"trace");
        JsonNode result=json.readTree(reply.body());
        boolean refused=expected==422;
        if (refused) {
            require("FILE_THREAT_DETECTED".equals(result.path("code").asString())
                    && trace.equals(result.path("requestId").asString())
                    && result.path("details").isObject() && result.path("details").size()==1
                    && "FILE_THREAT_DETECTED".equals(result.at("/details/reasonCode").asString())
                    && !result.toString().toUpperCase(java.util.Locale.ROOT).contains("EICAR"),"error");
        }
        require(db.sql("""
                SELECT COUNT(*) FROM audit_events WHERE request_id=? AND action=? AND outcome=?
                AND (?=0 OR reason_code='FILE_THREAT_DETECTED')
                """).params(trace,action,refused?"DENIED":"SUCCESS",refused?1:0)
                .query(Integer.class).single()==1,"audit");
        return result;
    }

    /** 合成样本经过真实 Tomcat multipart 解析，测试记录不包含原始请求或正文。 */
    private JsonNode upload(HttpClient client,String path,String previous,byte[] body,boolean zip,int expected) throws Exception {
        String boundary="scan-"+UUID.randomUUID();
        String param=previous==null?"securityLevel":"expectedCurrentVersionId";
        String value=previous==null?"INTERNAL":previous;
        String part="--"+boundary+"\r\nContent-Disposition: form-data; name=\"";
        String prefix=part+param+"\"\r\n\r\n"+value+"\r\n"+part+"file\"; filename=\""+UUID.randomUUID()
                +(zip?".zip":".txt")+"\"\r\nContent-Type: "+(zip?"application/zip":"text/plain")+"\r\n\r\n";
        var bytes=new ByteArrayOutputStream();
        bytes.writeBytes(prefix.getBytes(StandardCharsets.US_ASCII));
        bytes.writeBytes(body);
        bytes.writeBytes(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.US_ASCII));
        return send(client,path,"multipart/form-data; boundary="+boundary,bytes.toByteArray(),expected,
                previous==null?"FILE_UPLOAD":"FILE_VERSION_UPLOADED");
    }

    private String snapshot(String id) throws Exception {
        try (var paths=Files.walk(Path.of(env.getRequiredProperty("MIYU_FILE_STORAGE_DIRECTORY")))) {
            return db.sql("""
                    SELECT CONCAT((SELECT COUNT(*) FROM file_entries),':',COUNT(*),':',SUM(size_bytes),':',
                    (SELECT current_version_id FROM file_entries WHERE id=?)) FROM file_versions
                    """).param(id).query(String.class).single()+":"+paths.filter(Files::isRegularFile).count();
        }
    }

    /** 用正常下载回读受阻后的当前版本以及恢复后的首版，不将受拒上传当作准入成功。 */
    private void compare(HttpClient client,String id,byte[] input) throws Exception {
        var request=service.request("https","/files/"+id+"/download").header("Authorization",authorization).build();
        var response=client.send(request,HttpResponse.BodyHandlers.ofByteArray());
        require(response.statusCode()==200 && "TLSv1.3".equals(response.sslSession().orElseThrow().getProtocol())
                && Arrays.equals(response.body(),input),"download");
    }

    @Test
    void scanBeforeCommit() throws Exception {
        service.env=env;
        service.port=port;
        service.sessions=sessions;
        require(!Boolean.getBoolean("jdk.internal.httpclient.disableHostnameVerification"),"hostname");
        require(env.getRequiredProperty("miyu.upload.clamav-port").equals("3310"),"engine");
        authorization=service.login("jw","OWNER");
        byte[] first="合成首版".getBytes(StandardCharsets.UTF_8);
        byte[] next="合成更新版".getBytes(StandardCharsets.UTF_8);
        // 官方无害 EICAR 验收标记和含它的单条目压缩包仅作本次测试输入。
        byte[] marker="X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
                .getBytes(StandardCharsets.US_ASCII);
        var zipped=new ByteArrayOutputStream();
        try (var out=new ZipOutputStream(zipped)) {
            out.putNextEntry(new ZipEntry("notice.txt"));
            out.write(marker);
            out.closeEntry();
        }
        try (var client=service.client()) {
            var file=upload(client,"/files",null,first,false,201);
            String id=file.get("id").asString();
            String a=file.get("currentVersionId").asString();
            String versions="/files/"+id+"/versions";
            String b=upload(client,versions,a,next,false,201).get("id").asString();
            String baseline=snapshot(id);
            require(baseline.equals("1:2:"+(first.length+next.length)+":"+b+":2"),"before");
            upload(client,"/files",null,marker,false,422);
            require(snapshot(id).equals(baseline),"text");
            upload(client,"/files",null,zipped.toByteArray(),true,422);
            require(snapshot(id).equals(baseline),"archive");
            upload(client,versions,b,marker,false,422);
            require(snapshot(id).equals(baseline),"version");
            compare(client,id,next);
            var restored=send(client,versions+"/"+a+"/restorations","application/json",
                    json.writeValueAsBytes(Map.of("expectedCurrentVersionId",b)),201,"FILE_VERSION_RESTORED");
            require(restored.path("number").asInt()==3 && a.equals(restored.path("restoreFromId").asString()),"restore");
            compare(client,id,first);
            require(traces.size()==6,"writes");
        }
    }
}
