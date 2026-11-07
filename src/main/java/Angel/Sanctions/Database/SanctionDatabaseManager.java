package Angel.Sanctions.Database;

import Angel.FileGarbageTruck;
import Angel.RuntimeTypeAdapterFactory;
import Angel.Sanctions.SanctionLogic;
import Angel.Security.FileEncryptionManager;
import Angel.ZoneIDInstanceCreator;
import Angel.ZonedDateTimeAdapter;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

public class SanctionDatabaseManager extends Timer implements SanctionLogic {
    private final Logger log = LogManager.getLogger(SanctionDatabaseManager.class);
    private final Path databasePath = Paths.get(".", "data", "sanctiondata.json");
    private final Gson gson;
    private SanctionDatabaseContainer container;
    private final FileGarbageTruck fileGarbageTruck = new FileGarbageTruck("Sanctions", "db-backups/Sanctions", 15);

    public SanctionDatabaseManager() {
        RuntimeTypeAdapterFactory<SanctionInfo> sanctionAdapterFactory =
                RuntimeTypeAdapterFactory.of(SanctionInfo.class, "type")
                        .registerSubtype(SuspensionInfo.class, "Suspension")
                        .registerSubtype(BanInfo.class, "Ban");

        this.gson = new GsonBuilder()
                .registerTypeAdapter(ZoneId.class, new ZoneIDInstanceCreator())
                .registerTypeAdapter(ZonedDateTime.class, new ZonedDateTimeAdapter())
                .registerTypeAdapterFactory(sanctionAdapterFactory)
                .excludeFieldsWithoutExposeAnnotation()
                .setPrettyPrinting()
                .create();
    }

    public SanctionDatabaseContainer loadDatabase() {
        try {
            if (!databasePath.toFile().exists()) {
                log.error("Unable to find a Sanction Database File! Returning New Container!");
                this.container = new SanctionDatabaseContainer();
            }
            else {
                String decryptedJson = FileEncryptionManager.readEncryptedFile(databasePath.toFile(), "Sanction Database");
                if (!decryptedJson.isEmpty()) {
                    this.container = gson.fromJson(decryptedJson, SanctionDatabaseContainer.class);
                }
                else {
                    log.error("Unable to load Sanction Database from encrypted file! Returning new database!");
                    this.container = new SanctionDatabaseContainer();
                }
            }
            return container;
        }
        finally {
            startExpiryTimer();
        }
    }

    public void saveDatabase() {

        while (true) {
            try {
                File backupFile = new File("db-backups/Sanctions/sanctiondata - " +
                        Calendar.getInstance().getTime().toString().replace(':', ' ') + ".json");

                Files.move(databasePath, Paths.get(backupFile.getAbsolutePath()));
                break;
            }
            catch (NoSuchFileException e) {
                log.warn("sanctiondata.json does not exist");
                break;
            }
            catch (IOException e) {
                log.error("Unable to save backup sanctiondata file: {}", e.getMessage(), e);
            }
        }

        fileGarbageTruck.dumpFiles();

        String decryptedJson = gson.toJson(container);

        FileEncryptionManager.writeEncryptedFile(databasePath.toFile(), decryptedJson, "Sanction Database");

        log.info("sanctiondata.json file successfully saved");
    }

    private void startExpiryTimer() {
        log.info("Sanction Expiry Timer is Starting...");
        this.scheduleAtFixedRate(new TimerTask() {
            @Override
            public void run() {
                ZonedDateTime now = ZonedDateTime.now();
                List<Long> staleOrExpiredIds = new ArrayList<>();

                boolean changesMade = false;

                for (SanctionInfo record : container.getSanctionList()) {
                    boolean isApplied = record.sanctionApplied();
                    boolean isExpired = now.isAfter(record.getExpiryDate());

                    if (isExpired) {
                        if (isApplied) {
                            // State 1: Expired AND still applied on Discord -> Remove/Reverse it
                            log.info("Sanction expired for ID {}. Reversing and removing.", record.getDiscordID());
                            record.reverseSanction();
                            staleOrExpiredIds.add(record.getDiscordID());
                            changesMade = true;
                        }
                        else {
                            // State 2: Expired AND already unbanned (another bot cleared it) -> Just clean up DB
                            log.info("Sanction expired and already missing on Discord for ID {}. Purging DB record.", record.getDiscordID());
                            staleOrExpiredIds.add(record.getDiscordID());
                            changesMade = true;
                        }
                    }
                    else {
                        // NOT expired yet
                        if (isApplied) {
                            // State 3: Active and valid -> Do nothing, everything is correct.
                        }
                        else {
                            // State 4: NOT expired, but NOT applied -> Someone unbanned them prematurely! Reapply it.
                            log.warn("Sanction missing on Discord before expiry for ID {}. Reapplying.", record.getDiscordID());
                            record.reapplySanction();
                            changesMade = true;
                        }
                    }
                }

                // Safe batch removal outside the loop
                if (changesMade) {
                    for (long id : staleOrExpiredIds) {
                        container.removeSanction(id);
                    }
                    saveDatabase();
                }
            }
        }, 600000, 300000);
    }
}
