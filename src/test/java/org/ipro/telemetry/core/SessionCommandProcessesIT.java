package org.ipro.telemetry.core;

import static org.assertj.core.api.Assertions.*;
import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.ipro.telemetry.api.SessionKeys;
import org.ipro.telemetry.api.SessionTerminationService.State;
import org.ipro.telemetry.api.SessionTerminationService.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

@EnabledIfEnvironmentVariable(named="DIAGNOSTICS_TEST_DATABASE_URL",matches="jdbc:postgresql://.*")
class SessionCommandProcessesIT {
    @TempDir Path directory;
    @Test void onlyExactLoginIsRevokedAndRestartDoesNotRestoreItsCookie() throws Exception {
        var source=source(); var jdbc=new JdbcTemplate(source);
        String schema="command_processes_"+UUID.randomUUID().toString().replace("-","");
        jdbc.execute("CREATE SCHEMA "+schema); source.setSchema(schema);
        try(var ddl=source.getConnection()) {
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-session-commands-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-session-revocation-postgresql.sql")).populate(ddl);
            var context=SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(context);
            var clock=new DbClock(source,Duration.ofMinutes(1),Duration.ofSeconds(2),2);
            var service=new SessionTerminationServiceImpl(jdbc,clock,true,Duration.ofMinutes(3),Duration.ofSeconds(10),2,500,5, CommandAuditStub.INSTANCE);
            String[] oldAddress;
            try(var b=new Jvm("B",schema)) {
                try(var a=new Jvm("A",schema)) {
                    oldAddress=a.request("id").split("\\|"); String[] other=b.request("id").split("\\|");
                    assertThat(oldAddress[0]).isNotEqualTo(other[0]);
                    await(()->jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE state='ACTIVE'",Integer.class)==4);
                    await(()->jdbc.queryForObject("SELECT count(*) FROM diag_instance WHERE capabilities LIKE '%SESSION_TERMINATION%'",Integer.class)==2);
                    var target=new Target(UUID.fromString(oldAddress[0]),UUID.fromString(oldAddress[1]),"alice");
                    var command=service.request(UUID.randomUUID(),target,"two JVM acceptance");
                    await(()->service.find(command.commandId()).orElseThrow().state()==State.DONE);
                    assertThat(service.find(command.commandId()).orElseThrow().resultCode()).isEqualTo("REVOKED");
                    assertThat(a.request("gate "+oldAddress[1])).isEqualTo("401");
                    assertThat(a.request("gate "+oldAddress[2])).isEqualTo("200");
                    assertThat(b.request("gate "+other[1])).isEqualTo("200");
                    assertThat(b.request("gate "+other[2])).isEqualTo("200");
                    assertThat(jdbc.queryForObject("SELECT state FROM diag_session WHERE session_key=?",String.class,target.sessionKey())).isEqualTo("CLOSING");
                    long version=jdbc.queryForObject("SELECT snapshot_version FROM diag_instance WHERE run_id=?",Long.class,target.runId());
                    await(()->jdbc.queryForObject("SELECT snapshot_version FROM diag_instance WHERE run_id=?",Long.class,target.runId())>version);
                    assertThat(a.request("gate "+oldAddress[1])).isEqualTo("401");
                }
                try(var restarted=new Jvm("A-restarted",schema)) {
                    String[] fresh=restarted.request("id").split("\\|");
                    assertThat(fresh[0]).isNotEqualTo(oldAddress[0]); assertThat(fresh[1]).isNotEqualTo(oldAddress[1]);
                    assertThat(restarted.request("gate "+oldAddress[1])).isEqualTo("401");
                    assertThat(restarted.request("gate "+fresh[1])).isEqualTo("200");
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM diag_command",Integer.class)).isEqualTo(1);
                    System.out.println("Session termination JVM runs: old="+oldAddress[0]+", restarted="+fresh[0]);
                }
            }
        } finally { SecurityContextHolder.clearContext(); jdbc.execute("DROP SCHEMA "+schema+" CASCADE"); }
    }
    private static DriverManagerDataSource source() {
        return new DriverManagerDataSource(System.getenv("DIAGNOSTICS_TEST_DATABASE_URL"),System.getenv("DIAGNOSTICS_TEST_DATABASE_USER"),System.getenv("DIAGNOSTICS_TEST_DATABASE_PASSWORD"));
    }
    @Test void ownerLossWithUnconfirmedEffectDoesNotLetAnotherJvmInventATerminalResult() throws Exception {
        var source=source(); var jdbc=new JdbcTemplate(source);
        String schema="command_owner_loss_"+UUID.randomUUID().toString().replace("-","");
        jdbc.execute("CREATE SCHEMA "+schema); source.setSchema(schema);
        try(var ddl=source.getConnection()) {
            new ResourceDatabasePopulator(new FileSystemResource("scripts/telemetry-registry-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-job-lease-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-session-commands-postgresql.sql"),
                    new FileSystemResource("scripts/telemetry-session-revocation-postgresql.sql")).populate(ddl);
            SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated("operator",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            var clock=new DbClock(source,Duration.ofMinutes(1),Duration.ofSeconds(2),2);
            var service=new SessionTerminationServiceImpl(jdbc,clock,true,Duration.ofSeconds(2),Duration.ofSeconds(10),2,500,5,CommandAuditStub.INSTANCE);
            try(var other=new Jvm("survivor",schema); var owner=new Jvm("lost-owner",schema)) {
                var address=owner.request("id").split("\\|"); other.request("id");
                await(()->jdbc.queryForObject("SELECT count(*) FROM diag_session WHERE state='ACTIVE'",Integer.class)==4);
                owner.request("fail-ack");
                var command=service.request(UUID.randomUUID(),new Target(UUID.fromString(address[0]),UUID.fromString(address[1]),"alice"),"owner loss after revocation");
                await(()->{try{return owner.request("receipts").equals("1");}catch(Exception e){throw new RuntimeException(e);}});
                assertThat(owner.request("gate "+address[1])).isEqualTo("401");
                assertThat(service.find(command.commandId()).orElseThrow().state()).isEqualTo(State.PENDING);
                owner.process.destroyForcibly(); assertThat(owner.process.waitFor(5,TimeUnit.SECONDS)).isTrue();
                while(Instant.now().isBefore(command.expiresAt().plusMillis(300))) Thread.sleep(25);
                assertThat(service.find(command.commandId()).orElseThrow().state()).isEqualTo(State.PENDING);
                try(var replacement=new Jvm("replacement",schema)) {
                    var fresh=replacement.request("id").split("\\|");
                    assertThat(fresh[0]).isNotEqualTo(address[0]);
                    assertThat(replacement.request("gate "+address[1])).isEqualTo("401");
                    assertThat(replacement.request("gate "+fresh[1])).isEqualTo("200");
                    assertThat(service.find(command.commandId()).orElseThrow().state()).isEqualTo(State.PENDING);
                }
            }
        } finally {SecurityContextHolder.clearContext();jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    }
    private static void await(BooleanSupplier condition) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(!condition.getAsBoolean()) { if(System.nanoTime()>deadline)throw new AssertionError("Owner did not confirm/publish within 10 seconds"); Thread.sleep(25); }
    }
    private final class Jvm implements AutoCloseable {
        final String name; final Process process; final BufferedWriter commands; int sequence;
        Jvm(String name,String schema) throws Exception {
            this.name=name; Path args=directory.resolve(name+".args");
            String classpath=System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")).replace('\\','/');
            Files.writeString(args,"-Dfile.encoding=UTF-8\n-cp\n\""+classpath+"\"\n"+Worker.class.getName()+"\n"+schema+"\n\""+directory.toString().replace('\\','/')+"\"\n"+name+"\n");
            process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"@"+args)
                    .redirectErrorStream(true).redirectOutput(directory.resolve(name+".log").toFile()).start();
            commands=new BufferedWriter(new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8));
        }
        String request(String command)throws Exception {
            int id=++sequence; commands.write(id+" "+command+"\n"); commands.flush();
            Path reply=directory.resolve(name+"."+id); long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            while(!Files.exists(reply)) {
                if(!process.isAlive()||System.nanoTime()>deadline)throw new AssertionError(Files.readString(directory.resolve(name+".log")));
                Thread.sleep(20);
            }
            return Files.readString(reply);
        }
        @Override public void close()throws Exception {
            commands.close(); if(!process.waitFor(5,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS);}
        }
    }
    public static final class Worker {
        public static void main(String[] args)throws Exception {
            var source=source(); source.setSchema(args[0]);
            var clock=new DbClock(source,Duration.ofMinutes(1),Duration.ofSeconds(2),2);
            var identity=new TelemetryRunIdentity(args[2],TelemetryRunIdentity.Kind.DEV,"command-process-test");
            var presence=new LocalPresenceRegistry(clock); UUID first=UUID.randomUUID(),second=UUID.randomUUID();
            presence.login(first,"alice",()->true);presence.login(second,"alice",()->true);
            var ackUnavailable=new java.util.concurrent.atomic.AtomicBoolean();
            var commandSource=new org.springframework.jdbc.datasource.DelegatingDataSource(source) {
                @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                    var connection=super.getConnection();
                    return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{java.sql.Connection.class},(p,m,a)->{
                        if(m.getName().equals("prepareStatement") && a[0] instanceof String sql && sql.startsWith("UPDATE diag_command SET state=") && ackUnavailable.get())
                            throw new java.sql.SQLException("Owner ACK unavailable","08006");
                        try{return m.invoke(connection,a);}catch(java.lang.reflect.InvocationTargetException e){throw e.getCause();}
                    });
                }
            };
            var executor=new SessionCommandExecutor(commandSource,clock,presence,identity,Duration.ofMillis(100),32,256,2,500,5, CommandAuditStub.INSTANCE);
            var publisher=new RegistryPublication(source,clock,identity,NoopEventSink.INSTANCE,Duration.ofMillis(100),
                    Duration.ofSeconds(3),Duration.ofSeconds(1),2,500,5,null,Duration.ofDays(7),presence);
            publisher.setSessionCommands(executor);
            try(var commands=new Scanner(System.in,StandardCharsets.UTF_8)) {
                executor.start(); publisher.start();
                while(commands.hasNextLine()) {
                    String[] command=commands.nextLine().split(" ",2);String result;
                    if(command[1].equals("id"))result=identity.origin().runId()+"|"+first+"|"+second;
                    else if(command[1].equals("fail-ack")){ackUnavailable.set(true);result="ok";}
                    else if(command[1].equals("receipts"))result=Integer.toString(presence.unconfirmedTerminations().size());
                    else if(command[1].startsWith("gate "))result=gate(presence,UUID.fromString(command[1].substring(5)));
                    else throw new IllegalArgumentException(command[1]);
                    Path reply=Path.of(args[1],args[2]+"."+command[0]);Path pending=reply.resolveSibling(reply.getFileName()+".pending");
                    Files.writeString(pending,result);Files.move(pending,reply);
                }
            }finally{executor.destroy();publisher.publishOnShutdown();publisher.destroy();}
        }
        private static String gate(LocalPresenceRegistry presence,UUID key)throws Exception {
            var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated("alice",null,List.of()));
            SecurityContextHolder.setContext(context);var request=new MockHttpServletRequest();var session=request.getSession();
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,context);
            SessionKeys.startInteractiveLogin((name,value)->session.setAttribute(name,key));
            var response=new MockHttpServletResponse();
            try{new SessionRevocationFilter(presence).doFilter(request,response,(incoming,outgoing)->{});return Integer.toString(response.getStatus());}
            finally{SecurityContextHolder.clearContext();}
        }
    }
}
