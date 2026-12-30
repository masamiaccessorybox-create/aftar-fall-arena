FROM eclipse-temurin:17-jdk AS build
WORKDIR /src
COPY ArenaServer.java Match.java Skill.java index.html /src/
COPY human.webp warrior.webp board-bg.webp /src/
RUN mkdir -p classes/img && javac -encoding UTF-8 -d classes ArenaServer.java Match.java Skill.java \
 && cp index.html classes/index.html \
 && cp human.webp warrior.webp board-bg.webp classes/img/ \
 && printf 'Main-Class: ArenaServer\n' > manifest.mf \
 && jar cfm ArenaServer.jar manifest.mf -C classes .
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /src/ArenaServer.jar /app/ArenaServer.jar
ENV PORT=8080
EXPOSE 8080
CMD ["java", "-jar", "ArenaServer.jar"]
