package android.provider;
import android.content.ContentResolver;
import android.net.Uri;
public class DocumentsContract {
    public static String getTreeDocumentId(Uri uri) { return ""; }
    public static Uri buildDocumentUriUsingTree(Uri tree, String doc) { return new Uri(); }
    public static Uri createDocument(ContentResolver res, Uri parent, String mime, String name) {
        return null;
    }
}