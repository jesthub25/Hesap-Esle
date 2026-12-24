import com.linkmc.libs.jda.api.JDABuilder;
import com.linkmc.libs.jda.api.exceptions.InvalidTokenException;
import com.linkmc.libs.jda.api.utils.data.DataObject;

/**
 * Paketlenmis (relocate edilmis) jar'i dener: sahte token ile Discord'a baglanip "gecersiz token"
 * cevabi alinabiliyorsa HTTP, JSON ve Kotlin kutuphaneleri dogru paketlenmistir.
 */
public class ShadedJarSmoke {
    public static void main(String[] args) throws Exception {
        for (String name : new String[]{"org.sqlite.JDBC", "com.linkmc.libs.sqlite.JDBC", "okhttp3.OkHttpClient",
                "kotlin.Unit", "net.dv8tion.jda.api.JDA", "org.slf4j.Logger"}) {
            if (ShadedJarSmoke.class.getClassLoader().getResource(name.replace('.', '/') + ".class") != null) {
                throw new AssertionError("Jar'da olmamali: " + name);
            }
        }
        Class.forName("com.linkmc.libs.jda.api.JDA");
        if (DataObject.fromJson("{\"a\":[1,2]}").getArray("a").length() != 2) throw new AssertionError("JSON");
        try {
            JDABuilder.createLight("gecersiz.token.deneme").build();
            throw new AssertionError("Sahte token kabul edildi");
        } catch (InvalidTokenException e) {
            System.out.println("OK: Discord'a ulasildi, sahte token reddedildi");
        }
        System.exit(0);
    }
}
