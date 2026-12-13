# Spring Framework

## Container

The ApplicationContext creates, holds, and wires all beans. It's a map of recipes (BeanDefinitions) plus a cache of created objects (beans).
Startup: read config and build BeanDefinitions, post-process definitions, create singletons and inject dependencies, 
post-process beans (proxies get created here), ready, then destroy callbacks on shutdown.
BeanFactory is the basic one. ApplicationContext adds eager startup, events, properties, and more. Always use the latter.


## Bean vs BeanDefinition

- BeanDefinition is the blueprint. A bean is the object created from it.
- A bean is just a plain object that Spring creates and manages, via @Component/@Service or @Bean methods.
- new on a @Service class gives you a plain object with no injection or proxy.

## Injection

- Constructor injection is preferred: final fields, never half-built, easy to test, and cycles show up at startup.
- @Autowired is optional on a constructor if the class has only one.
- Field injection needs @Autowired, and the field is null inside the constructor because injection happens after instantiation.

## Lifecycle

- Instantiate, populate dependencies, Aware callbacks, BeanPostProcessor before-init, init, BeanPostProcessor after-init (proxies), ready, then @PreDestroy on shutdown.
- Init hooks run in this order: @PostConstruct, then InitializingBean.afterPropertiesSet(), then custom init-method. Prefer @PostConstruct. InitializingBean is the older Spring-specific interface.

## Scopes

- Singleton is the default (one per container, shared across threads, so keep it stateless).
- Prototype creates a new bean per request to the container, with no destroy callbacks.
- Request and session scopes are web-only.
- Trap: a prototype injected into a singleton is injected only once. Fix with ObjectProvider.getObject() or a scoped proxy.
- Keep long-lived beans stateless and keep per-user state elsewhere (parameters, session, database).

## Circular dependencies

- Constructor injection fails at startup (BeanCurrentlyInCreationException).
- Field and setter injection could work via the early-reference cache, but Boot 2.6+ prohibits cycles by default.
- Real fix: extract what each side borrows into separate classes so dependencies point one way. @Lazy is a quick workaround that hides the design problem.

## How beans are found and defined

Spring needs to know which classes become beans. There are two ways.

- Component scanning (your own classes)

Annotate the class, and Spring finds it by searching packages.

```
@Service
public class OrderService { }
```
@Component is the base annotation.
@Service, @Repository, @Controller are @Component with a more specific meaning. @Repository also translates database exceptions into Spring's own.
Scanning is switched on by @ComponentScan("com.shop"). It covers that package and all sub-packages.
In Spring Boot, @SpringBootApplication already includes it. It scans the package of the class it sits on. 
A @Service outside that package tree is silently never found.

- @Bean methods (classes you can't annotate)

For third-party classes, or when you need custom construction, you write the creation code yourself inside a @Configuration class.

```
@Configuration
public class AppConfig {
    @Bean
    public PaymentClient paymentClient() {
        return new PaymentClient("https://pay.example.com");
    }
}
```
The method name becomes the bean name (paymentClient), and the return value is the bean. 
Spring calls the method once and caches the result, since scope is singleton by default.

- When to use which:

Your own class: annotate it.
Library class, or setup that needs logic: @Bean.

Why @Configuration and not just @Component? Both work, but @Configuration classes are proxied, so that calling one @Bean method from another returns the same cached bean instead of creating a new one.

```
@Configuration
public class AppConfig {
    @Bean
    public A a() { return new A(b()); }   // b() returns the cached singleton, not a new B
    
    @Bean
    public B b() { return new B(); }
}
```

With plain @Component instead of @Configuration, b() would run as an ordinary Java call and create a second B.


## Choosing which bean gets injected

Default: Spring looks at the type of the dependency and finds the bean of that type.

If there are two candidates for a bean type:

```
@Service
public class StripeClient implements PaymentClient { }

@Service
public class PaypalClient implements PaymentClient { }
```

Now PaymentClient matches two beans, and Spring doesn't know which to pick. It fails at startup with NoUniqueBeanDefinitionException.

Three ways to resolve it:

- @Primary: marks one bean as the default winner.
```
@Service
@Primary
public class StripeClient implements PaymentClient { }
```

- @Qualifier: the injection point names the bean it wants. The default bean name is the class name with a lowercase first letter (paypalClient).
```
public OrderService(@Qualifier("paypalClient") PaymentClient client) { }
```
- Match by parameter name: 

If nothing else decides it, Spring falls back to comparing the parameter name with the bean name. So a parameter named stripeClient would pick stripeClient. 
It works, but it's fragile because renaming a variable changes behavior, so prefer @Qualifier.
Which wins if both are used: @Qualifier beats @Primary.

Injecting all of them: ask for a collection and Spring injects every bean of that type.
```
public OrderService(List<PaymentClient> clients) { }              // both beans
public OrderService(Map<String, PaymentClient> clients) { }       // key = bean name
```

This is handy for the strategy pattern: pick an implementation at runtime by name.

## Externalized configuration

The idea: values that change between environments (DB URL, API keys, timeouts) should not be hard-coded. 
They live outside the code, and Spring injects them.

Where they come from (Spring Boot): application.properties or application.yml, environment variables, 
command-line arguments, and more. All of these are merged into one thing called the Environment, and each has a priority. 
Higher priority overrides lower.

Roughly: **command-line args > environment variables > application.properties > defaults in code**

Properties file:
```
payment.url=https://pay.example.com
payment.timeout=5s
```

Way 1: @Value injects a single value.
```
@Service
public class PaymentClient {
    private final String url;

    public PaymentClient(@Value("${payment.url:2s}") String url) {
        this.url = url;
    }
}
```

- ${payment.url} is a placeholder, resolved from the Environment.
- Default value: ${payment.timeout:2s} uses 2s if the property is missing.
- If the property is missing and there is no default, startup fails. That is good, because you find out immediately.

Way 2: @ConfigurationProperties binds a whole group of properties into one class.
```
@ConfigurationProperties(prefix = "payment")
public record PaymentProperties(String url, Duration timeout) { }
```
Spring maps payment.url to url and payment.timeout to timeout, converting types (5s becomes a Duration). 
You register it with @EnableConfigurationProperties(PaymentProperties.class) or @ConfigurationPropertiesScan on Spring boot
application class

```
@SpringBootApplication
@ConfigurationPropertiesScan
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(ShopApplication.class, args);
    }   
}
```

Which to use:

- One or two values: @Value.
- A group of related values: @ConfigurationProperties. It is type-safe, can be validated (@Validated), 
  and keeps settings in one class instead of scattered strings.

Profiles: different config per environment

A profile is a named set of beans and properties that is active only in some environments (dev, test, prod).

Properties: application-dev.properties and application-prod.properties are loaded on top of application.properties when that profile is active.
Beans: @Profile("dev") on a class or @Bean creates it only when dev is active.

```
@Service
@Profile("dev")
public class FakePaymentClient implements PaymentClient { }

@Service
@Profile("prod")
public class StripeClient implements PaymentClient { }
```

Profile is activated with spring.profiles.active=dev, as an environment variable SPRING_PROFILES_ACTIVE=dev, 
or a command-line argument. This also solves the "two beans of the same type" problem, since only one is active at a time.

Secrets: don't commit passwords in properties files. Pass them as environment variables or use a secrets manager (Vault, Kubernetes Secrets).

## Proxies and AOP

Some behaviours like logging, transaction management, security checks, time profiling etc are required at many places
in application.

```
public void placeOrder(Order o) {
  // begin transaction   <- same boilerplate in every method
  // ...real logic...
  // commit or rollback  <- same boilerplate in every method
}
```

Implementing them at every layer is too much of repetition, and change would need changes at many places.

Solution is to use proxies. A proxy is stand-in object that looks like our bean, sits in front of it, and forwards calls 
to the real one. It can run extra code before and after the call.

```
caller --> [ proxy ] --> real OrderService
              |
      extra code runs here
```

The caller doesn't know it is talking to a proxy.

AOP (Aspect-Oriented Programming): 
The idea is to write extra behavior once, in one place, and applying it to many methods. Spring implements AOP using proxies.
Four terms:
- Aspect: the class holding the extra behavior (e.g. logging).
- Advice: the actual code, and when it runs: @Before, @After, @Around.
- Pointcut: the rule for which methods get it (e.g. "all methods in com.shop.service").
- Join point: a method call where advice can run. In Spring AOP, it's always a method call on a bean.


```
@Aspect
@Component
public class TimingAspect {

    @Around("execution(* com.shop.service.*.*(..))")   // pointcut
    public Object time(ProceedingJoinPoint pjp) throws Throwable {
        long start = System.nanoTime();
        try {
            return pjp.proceed();                      // call the real method
        } finally {
            System.out.println(pjp.getSignature() + " took "
                + (System.nanoTime() - start) / 1_000_000 + " ms");
        }
    }
}
```
### Ways to define pointcuts

Naming patterns for pointcuts:
```
@Around("execution(* com.shop.service.OrderService.placeOrder(..))")   // one method only
@Around("execution(* com.shop.service.OrderService.place*(..))")       // names starting with "place"
@Around("execution(* com.shop.service.*.*(..))")                       // every method in the package
```

Custom annotation for pointcuts:
```
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Timed { }
....
....
@Around("@annotation(com.shop.Timed)")
public Object time(ProceedingJoinPoint pjp) throws Throwable { ... }
....
....
@Service
public class OrderService {

    @Timed
    public void placeOrder(Order o) { ... }   // advice runs

    public void cancelOrder(long id) { ... }  // untouched
}
```
This is how @Transactional works. It's an annotation, and Spring has an aspect with the pointcut "methods annotated with @Transactional". 
We can put it on one method or on the whole class.

BeanPostProcessor checks each new bean against the pointcuts. If any match, it doesn't put the real bean in the container. 
It puts a proxy wrapping the real bean there. So when another bean gets OrderService injected, it actually receives the proxy.
The proxy is created for the whole bean if any method matches. When a call arrives, the proxy checks "does this method match the pointcut?" 
If yes, it runs the advice and then the real method. If no, it just calls the real method.

### How Spring builds the proxy

#### JDK dynamic proxy

- Works only if bean implements an interface.
- The proxy implements the same interface and forwards calls to the real bean.

```
public interface OrderService { void placeOrder(Order o); }

@Service
public class OrderServiceImpl implements OrderService { ... }
```
The proxy is an OrderService, but it is not an OrderServiceImpl. So you can inject it as OrderService, but not as OrderServiceImpl (that fails with a type mismatch).

#### CGLIB proxy

- Works on plain classes, no interface needed.
- It generates a subclass of your class and overrides its methods to add the advice.

```
@Service
public class OrderService { ... }   // no interface
```

The proxy is OrderService$$SpringCGLIB$$0, a subclass of OrderService, so injecting by the class type works.

Limits of CGLIB (because it subclasses):

- A final class cannot be proxied.
- final methods can't be overridden, so advice silently doesn't run on them.
- private methods can't be overridden either, so no advice.
- Needs a constructor Spring can call (modern Spring handles this for you).
  
#### Which one Spring picks:

- Plain Spring: interface present means JDK proxy, otherwise CGLIB.
- Spring Boot: CGLIB by default, even when an interface exists (spring.aop.proxy-target-class=true). This avoids the "injected by class type fails" surprise.

#### Practical consequences:

- Don't make @Transactional or aspect-targeted methods final or private. The annotation is ignored without any error.
- Don't expect new to give you proxy behavior. Only the container-created bean is wrapped.

#### self-invocation trap

Advice runs only when a call goes through the proxy. A call from inside the same object never goes through it.

```
@Service
public class OrderService {

    public void placeOrder(Order o) {
        // ...
        sendReceipt(o);          // plain call on "this"
    }

    @Transactional
    public void sendReceipt(Order o) { ... }
}
```

Someone calls placeOrder() from outside. They hold the proxy, so the call goes proxy → real object. 
Inside placeOrder(), the code says sendReceipt(o), which means this.sendReceipt(o). this is the real object, not the proxy. 
So the call goes directly to the method, skipping the proxy, and @Transactional is silently ignored.

```
outside caller --> Proxy --> real.placeOrder()
                                    |
                                    +--> this.sendReceipt()   (direct, proxy is bypassed)
```

Fix:

Move the method to another bean. Then the call crosses a bean boundary and goes through that bean's proxy.
```
@Service
public class ReceiptService {
  @Transactional
  public void sendReceipt(Order o) { ... }
}

@Service
public class OrderService {
  private final ReceiptService receiptService;   // injected: this is a proxy
  public void placeOrder(Order o) { receiptService.sendReceipt(o); }
}
```

## TODOs

App skeleton (new module in your project)
Spring Boot internals: how SpringApplication.run() works, how auto-configuration is found, conditions, overriding, the --debug report, starters and BOM, embedded server, Actuator
Spring modules map (spring-core, context, aop, tx, jdbc, orm, webmvc, and so on)
Spring MVC / REST
DB layer: JDBC, connection pool, @Transactional, Hibernate/JPA
Spring Data
Spring Security
Testing
Caching, async, scheduling, events
Messaging (Kafka)
Spring Cloud
Optional: WebFlux, Batch, Integration, AI
Design and craftsmanship: SOLID, design patterns, API design, testing
HLD / LLD: design patterns, modular
